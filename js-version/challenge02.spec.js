// @ts-check
const fs = require('fs');
const path = require('path');
const { test, expect } = require('@playwright/test');
const sharp = require('sharp');
const { createScheduler, createWorker } = require('tesseract.js');

const TARGET_URL = 'https://rpachallengeocr.azurewebsites.net/';
const OUTPUT_CSV_PATH = path.resolve(__dirname, '..', 'output', 'result_js.csv');
const KEEP_OPEN = process.env.KEEP_OPEN !== 'false';
const OCR_WORKERS = 6;

const MONTH_MAP = {
  jan: '01',
  feb: '02',
  mar: '03',
  apr: '04',
  may: '05',
  jun: '06',
  jul: '07',
  aug: '08',
  sep: '09',
  oct: '10',
  nov: '11',
  dec: '12'
};

function parseDdMmYyyy(dateStr) {
  const [dd, mm, yyyy] = dateStr.trim().split('-').map(Number);
  return new Date(yyyy, mm - 1, dd);
}

function getTodayDateOnly() {
  const now = new Date();
  return new Date(now.getFullYear(), now.getMonth(), now.getDate());
}

function parseCurrency(raw) {
  let cleaned = raw.replace(/[\s$€£]/g, '').replace(/[Oo]/g, '0');
  const lastDot = cleaned.lastIndexOf('.');
  if (lastDot !== -1) {
    const intPart = cleaned.slice(0, lastDot).replace(/[.,]/g, '');
    const decPart = cleaned.slice(lastDot + 1).replace(/[.,]/g, '');
    cleaned = `${intPart}.${decPart}`;
  } else {
    cleaned = cleaned.replace(/,/g, '');
  }
  const val = Number.parseFloat(cleaned);
  return Number.isFinite(val) ? val : null;
}

function parseDateToDdMmYyyy(text) {
  const mIso = text.match(/\b(\d{4})-(\d{2})-(\d{2})\b/);
  if (mIso) {
    return `${mIso[3]}-${mIso[2]}-${mIso[1]}`;
  }
  const mTxt = text.match(/\b([A-Za-z]{3})\s+(\d{1,2})[.,]\s*(\d{4})\b/);
  if (mTxt) {
    const mm = MONTH_MAP[mTxt[1].toLowerCase()];
    const dd = mTxt[2].padStart(2, '0');
    const yyyy = mTxt[3];
    if (mm) return `${dd}-${mm}-${yyyy}`;
  }
  return '';
}

function parseInvoiceNo(text) {
  const m2 = text.match(/Invoice\s*#\s*(\d+)/i);
  if (m2) return m2[1];
  const m1 = text.match(/#\s*(\d{3,})/);
  if (m1) return m1[1];
  return '';
}

function extractVerifiedTotal(text) {
  const lines = text
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter((l) => l.length > 0);

  const amounts = [];
  const amtRegex = /[\$€£]?\s*([\d][\d\s,.]*\.[\dOo]{2})\b/g;
  for (const line of lines) {
    if (line.includes('#') || /^po\s+/i.test(line)) continue;
    let m;
    while ((m = amtRegex.exec(line)) !== null) {
      const v = parseCurrency(m[1]);
      if (v !== null && v > 0) amounts.push(v);
    }
  }

  // Cross-validate Subtotal + Tax == Total
  if (amounts.length >= 3) {
    const total = amounts[amounts.length - 1];
    const tax = amounts[amounts.length - 2];
    const subtotal = amounts[amounts.length - 3];
    if (Math.abs(subtotal + tax - total) <= 0.02) {
      return total.toFixed(2);
    }
  }

  for (let i = lines.length - 1; i >= 0; i--) {
    const lower = lines[i].toLowerCase();
    if (lower.includes('balance due') || (lower.includes('total') && !lower.includes('subtotal') && !lower.includes('€'))) {
      const m = lines[i].match(/[\$€£]?\s*([\d][\d\s,.]*\.[\dOo]{2})\b/);
      if (m) {
        const v = parseCurrency(m[1]);
        if (v !== null && v > 0) return v.toFixed(2);
      }
    }
  }

  if (amounts.length > 0) {
    return amounts[amounts.length - 1].toFixed(2);
  }
  return '';
}

/**
 * Ultra-fast Composite ROI Strip OCR pipeline (1 OCR job per invoice -> 6 invoices = 1 parallel wave):
 * - Template 1 (816x1056): combines 2 compact ROIs (company + right header) into 1 vertical strip
 * - Template 2 (793x1122): combines 3 compact ROIs (company + date/no + subtotal/tax/total) into 1 vertical strip
 * If any field is empty or fails regex/math validation, automatically falls back to full-image OCR.
 */
async function extractInvoiceFastWithFallback(scheduler, invoiceUrl) {
  const response = await fetch(invoiceUrl);
  if (!response.ok) {
    throw new Error(`Failed to download invoice (${response.status}): ${invoiceUrl}`);
  }
  const rawBuffer = Buffer.from(await response.arrayBuffer());
  const meta = await sharp(rawBuffer).metadata();
  const width = meta.width || 800;
  const height = meta.height || 1000;

  // Instant template detection from image dimensions (<0.1ms)
  const isTemplate1 = width > 800 && height < 1100;

  let roiResult = null;
  try {
    if (isTemplate1) {
      const [compBuf, rightBuf] = await Promise.all([
        sharp(rawBuffer)
          .extract({ left: 45, top: 174, width: 320, height: 28 })
          .resize({ width: 480, kernel: sharp.kernel.cubic })
          .grayscale()
          .png()
          .toBuffer(),
        sharp(rawBuffer)
          .extract({ left: 480, top: 76, width: 320, height: 145 })
          .resize({ width: 480, kernel: sharp.kernel.cubic })
          .grayscale()
          .linear(1.4, -40)
          .png()
          .toBuffer()
      ]);

      const compositePng = await sharp({
        create: { width: 510, height: 295, channels: 3, background: { r: 255, g: 255, b: 255 } }
      })
        .composite([
          { input: compBuf, left: 15, top: 12 },
          { input: rightBuf, left: 15, top: 68 }
        ])
        .png({ compressionLevel: 0 })
        .toBuffer();

      const {
        data: { text }
      } = await scheduler.addJob('recognize', compositePng);

      const lines = text
        .split(/\r?\n/)
        .map((l) => l.trim())
        .filter((l) => l.length > 0);
      const companyName = (lines[0] || '').replace(/\s+(?:INVOICE|Balance\s+Due)\b.*$/i, '').trim();
      const invoiceNo = parseInvoiceNo(text);
      const invoiceDate = parseDateToDdMmYyyy(text);
      const totalDue = extractVerifiedTotal(text);

      if (companyName && /^\d+$/.test(invoiceNo) && /^\d{2}-\d{2}-\d{4}$/.test(invoiceDate) && /^\d+\.\d{2}$/.test(totalDue)) {
        roiResult = { invoiceNo, invoiceDate, companyName, totalDue };
      }
    } else {
      // Template 2 (793x1122): combine 3 compact ROIs into 1 vertical strip (single OCR job per invoice)
      const [compBuf, hdrBuf, totBuf] = await Promise.all([
        sharp(rawBuffer)
          .extract({ left: 45, top: 50, width: 350, height: 48 })
          .resize({ width: 525, kernel: sharp.kernel.cubic })
          .grayscale()
          .png()
          .toBuffer(),
        sharp(rawBuffer)
          .extract({ left: 560, top: 92, width: 205, height: 50 })
          .resize({ width: 308, kernel: sharp.kernel.cubic })
          .grayscale()
          .png()
          .toBuffer(),
        sharp(rawBuffer)
          .extract({ left: 610, top: 615, width: 145, height: 85 })
          .resize({ width: 218, kernel: sharp.kernel.cubic })
          .grayscale()
          .png()
          .toBuffer()
      ]);

      const compositePng = await sharp({
        create: { width: 555, height: 320, channels: 3, background: { r: 255, g: 255, b: 255 } }
      })
        .composite([
          { input: compBuf, left: 15, top: 10 },
          { input: hdrBuf, left: 15, top: 95 },
          { input: totBuf, left: 15, top: 185 }
        ])
        .png({ compressionLevel: 0 })
        .toBuffer();

      const {
        data: { text }
      } = await scheduler.addJob('recognize', compositePng);

      const lines = text
        .split(/\r?\n/)
        .map((l) => l.trim())
        .filter((l) => l.length > 0);
      const companyName = (lines[0] || '').replace(/\s+INVOICE\b.*$/i, '').trim();
      const invoiceNo = parseInvoiceNo(text);
      const invoiceDate = parseDateToDdMmYyyy(text);

      // Strict Subtotal + Tax == Total cross-validation
      const nums = [];
      const re = /([\d,]+\.\d{2})/g;
      let m;
      while ((m = re.exec(text)) !== null) {
        const v = parseCurrency(m[1]);
        if (v !== null && v > 0) nums.push(v);
      }
      let totalDue = '';
      if (nums.length >= 3 && Math.abs(nums[nums.length - 3] + nums[nums.length - 2] - nums[nums.length - 1]) <= 0.02) {
        totalDue = nums[nums.length - 1].toFixed(2);
      }

      if (companyName && /^\d+$/.test(invoiceNo) && /^\d{2}-\d{2}-\d{4}$/.test(invoiceDate) && /^\d+\.\d{2}$/.test(totalDue)) {
        roiResult = { invoiceNo, invoiceDate, companyName, totalDue };
      }
    }
  } catch {
    roiResult = null;
  }

  if (roiResult) {
    return roiResult;
  }

  // Automatic fallback to full-image OCR to guarantee 100% accuracy
  console.log(`[Challenge02-JS] Falling back to full-image OCR for ${invoiceUrl}`);
  const fullPng = await sharp(rawBuffer)
    .resize({ width: width * 2, kernel: sharp.kernel.cubic })
    .grayscale()
    .png()
    .toBuffer();
  const {
    data: { text }
  } = await scheduler.addJob('recognize', fullPng);

  let headerText = '';
  if (!/#\s*\d{3,}/.test(text)) {
    const left = Math.floor(width * 0.62);
    const headerPng = await sharp(rawBuffer)
      .extract({ left, top: 0, width: width - left, height: Math.floor(height * 0.16) })
      .resize({ width: (width - left) * 3, kernel: sharp.kernel.cubic })
      .grayscale()
      .linear(1.5, -60)
      .png()
      .toBuffer();
    headerText = (await scheduler.addJob('recognize', headerPng)).data.text || '';
  }

  const lines = text
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter((l) => l.length > 0);

  let companyName = '';
  for (let i = 1; i < lines.length; i++) {
    const low = lines[i].toLowerCase();
    if (low.startsWith('bill to') || low.startsWith('att:')) break;
    if (/^\d{2,5}\s+[A-Za-z]/.test(lines[i])) {
      companyName = lines[i - 1]
        .replace(/\s+(?:INVOICE|Balance\s+Due)\b.*$/i, '')
        .replace(/^[^A-Za-z]+/, '')
        .trim();
      break;
    }
  }

  const combinedNo = `${text}\n${headerText}`;
  const invoiceNo = parseInvoiceNo(combinedNo) || (headerText.match(/\b(\d{4,7})\b/)?.[1] || '');
  const invoiceDate = parseDateToDdMmYyyy(text);
  const totalDue = extractVerifiedTotal(text);

  if (!companyName || !invoiceNo || !invoiceDate || !totalDue) {
    throw new Error(`Fallback OCR incomplete for ${invoiceUrl}: ${JSON.stringify({ companyName, invoiceNo, invoiceDate, totalDue })}`);
  }
  return { invoiceNo, invoiceDate, companyName, totalDue };
}

/**
 * Extracts all table rows across all pages directly from in-memory jQuery DataTables in 1 call
 * and jumps to the last page so #submit becomes visible (falls back to Next pagination if unavailable).
 */
async function extractAllTableRowsInstant(page) {
  const fromDataTables = await page.evaluate(() => {
    const $ = window.jQuery;
    if ($ && $.fn && $.fn.dataTable && $.fn.dataTable.isDataTable('#tableSandbox')) {
      const dt = $('#tableSandbox').DataTable();
      const allNodes = dt.rows().nodes().toArray();
      const rows = allNodes.map((tr) => {
        const tds = tr.querySelectorAll('td');
        const link = tds[3]?.querySelector('a');
        return {
          id: (tds[1]?.textContent || '').trim(),
          dueDateText: (tds[2]?.textContent || '').trim(),
          invoiceUrl: link ? link.href : ''
        };
      });
      // Jump directly to the last page so the page.dt event reveals #submit
      dt.page('last').draw('page');
      return rows;
    }
    return null;
  });

  if (fromDataTables && fromDataTables.length > 0) {
    return fromDataTables;
  }

  // Fallback when DataTables API is unavailable: iterate pagination quickly
  const rows = [];
  while (true) {
    const pageRows = await page.$$eval('#tableSandbox tbody tr', (trs) =>
      trs.map((tr) => {
        const tds = tr.querySelectorAll('td');
        const link = tds[3]?.querySelector('a');
        return {
          id: (tds[1]?.textContent || '').trim(),
          dueDateText: (tds[2]?.textContent || '').trim(),
          invoiceUrl: link ? link.href : ''
        };
      })
    );
    rows.push(...pageRows);

    const nextBtn = page.locator('#tableSandbox_next');
    const nextClass = (await nextBtn.getAttribute('class')) || '';
    if (nextClass.includes('disabled')) break;
    await nextBtn.click();
  }
  return rows;
}

test('Challenge 02 - Sub-Second ROI OCR & Parallel Promise.all', async ({ page }) => {
  // 0. Pre-warm OCR worker pool (including dummy recognize for WASM JIT) + HTTP connection BEFORE clicking START
  const scheduler = createScheduler();
  const dummyPng = await sharp({
    create: { width: 32, height: 32, channels: 3, background: { r: 255, g: 255, b: 255 } }
  })
    .png()
    .toBuffer();

  const [workers] = await Promise.all([
    Promise.all(Array.from({ length: OCR_WORKERS }, () => createWorker('eng'))),
    fetch(`${TARGET_URL}invoices/example.csv`).catch(() => null),
    page.goto(TARGET_URL, { waitUntil: 'domcontentloaded' })
  ]);
  workers.forEach((w) => scheduler.addWorker(w));
  await Promise.all(Array.from({ length: OCR_WORKERS }, () => scheduler.addJob('recognize', dummyPng)));

  try {
    const startBtn = page.locator('#start');
    await expect(startBtn).toBeVisible({ timeout: 20_000 });

    // 1. Click START (challenge timer begins here)
    await startBtn.click();

    // Wait for /seed AJAX to populate input#hash and render table rows
    await page.waitForFunction(
      () => {
        const hashEl = document.getElementById('hash');
        const rows = document.querySelectorAll('#tableSandbox tbody tr');
        return hashEl && hashEl.value && hashEl.value.trim().length > 0 && rows.length > 0;
      },
      { timeout: 15_000, polling: 10 }
    );

    // 2. Single-call DataTables extraction across all pages + early filter (Due Date <= today)
    const allRows = await extractAllTableRowsInstant(page);
    const today = getTodayDateOnly();
    const dueRows = allRows.filter(
      (r) => r.id && r.dueDateText && r.invoiceUrl && parseDdMmYyyy(r.dueDateText).getTime() <= today.getTime()
    );

    console.log(`[Challenge02-JS] Total rows: ${allRows.length} | Due invoices (Due Date <= today): ${dueRows.length}`);
    expect(dueRows.length).toBeGreaterThan(0);

    // 3. Parallel HTTP download + Composite ROI Crop OCR (Promise.all preserves exact table row order)
    const processedRows = await Promise.all(
      dueRows.map(async (row) => {
        const parsed = await extractInvoiceFastWithFallback(scheduler, row.invoiceUrl);
        return { ...row, ...parsed };
      })
    );

    // 4. Build CSV in memory and upload directly via Buffer (zero disk wait before stopping timer)
    const csvLines = ['ID,DueDate,InvoiceNo,InvoiceDate,CompanyName,TotalDue'];
    processedRows.forEach((r, idx) => {
      const line = [r.id, r.dueDateText, r.invoiceNo, r.invoiceDate, r.companyName, r.totalDue].join(',');
      csvLines.push(line);
      console.log(`[Challenge02-JS] Row ${idx + 1}: ${line}`);
    });
    const csvContent = csvLines.join('\n');

    await page.locator('#submit input[type="file"]').setInputFiles({
      name: 'result_js.csv',
      mimeType: 'text/csv',
      buffer: Buffer.from(csvContent, 'utf8')
    });

    // Persist a local CSV copy after upload has been triggered
    fs.mkdirSync(path.dirname(OUTPUT_CSV_PATH), { recursive: true });
    fs.writeFileSync(OUTPUT_CSV_PATH, csvContent, 'utf8');

    // 5. Verify passing result (CONGRATS!)
    const successContainer = page.locator('.success-container');
    await expect(successContainer).toBeVisible({ timeout: 15_000 });

    const badge = (await page.locator('.success-badge').innerText()).trim();
    const score = (await page.locator('.success-score').innerText()).trim();
    console.log('======================================================================');
    console.log(`[Challenge02-JS] STATUS : ${badge}`);
    console.log(`[Challenge02-JS] RESULT : ${score}`);
    console.log('======================================================================');

    expect(badge.toUpperCase()).toBe('CONGRATS!');

    if (KEEP_OPEN) {
      console.log('[Challenge02-JS] Browser left open for screenshots. Close Chrome when done.');
      try {
        await page.waitForEvent('close', { timeout: 0 });
      } catch {
        // User closed the browser
      }
    }
  } finally {
    await scheduler.terminate();
  }
});
