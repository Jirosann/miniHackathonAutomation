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

  // Validasi silang Subtotal + Tax == Total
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
 * Jalur super-cepat Composite ROI Strip OCR (1 job OCR per invoice -> 6 invoice = 1 putaran paralel penuh!):
 * - Template 1 (816x1056): gabung 2 ROI mungil (company + right header) menjadi 1 strip vertikal kecil
 * - Template 2 (793x1122): gabung 3 ROI mungil (company + date/no + subtotal/tax/total) menjadi 1 strip vertikal kecil
 * Jika ada 1 field saja yang kosong atau gagal validasi regex/matematika, otomatis fallback ke full-image OCR!
 */
async function extractInvoiceFastWithFallback(scheduler, invoiceUrl) {
  const response = await fetch(invoiceUrl);
  if (!response.ok) {
    throw new Error(`Gagal download invoice (${response.status}): ${invoiceUrl}`);
  }
  const rawBuffer = Buffer.from(await response.arrayBuffer());
  const meta = await sharp(rawBuffer).metadata();
  const width = meta.width || 800;
  const height = meta.height || 1000;

  // Deteksi instan template berdasarkan dimensi gambar (<0.1ms)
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
      // Template 2 (793x1122): gabung 3 ROI mungil ke 1 strip vertikal (1 job OCR saja per invoice!)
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

      // Verifikasi ketat Subtotal + Tax == Total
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

  // Fallback otomatis ke full-image OCR agar akurasi selalu terjaga 100%
  console.log(`[Challenge02-JS] Fallback full-image OCR untuk ${invoiceUrl}`);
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
    throw new Error(`Fallback OCR tidak lengkap untuk ${invoiceUrl}: ${JSON.stringify({ companyName, invoiceNo, invoiceDate, totalDue })}`);
  }
  return { invoiceNo, invoiceDate, companyName, totalDue };
}

/**
 * Mengekstrak seluruh baris tabel dari jQuery DataTables di memori dalam 1 panggilan instan
 * sekaligus lompat ke halaman terakhir agar #submit langsung visible (fallback ke klik Next bila perlu).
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
      // Lompat langsung ke halaman terakhir agar event page.dt memunculkan #submit
      dt.page('last').draw('page');
      return rows;
    }
    return null;
  });

  if (fromDataTables && fromDataTables.length > 0) {
    return fromDataTables;
  }

  // Fallback jika DataTables API tidak tersedia: iterasi pagination cepat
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
  // 0. Pre-warm worker pool OCR (termasuk 1 dummy recognize untuk WASM JIT) + koneksi HTTP SEBELUM START!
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

    // 1. Klik START (timer challenge mulai berjalan di sini)
    await startBtn.click();

    // Tunggu AJAX /seed selesai: input#hash terisi & baris tabel siap
    await page.waitForFunction(
      () => {
        const hashEl = document.getElementById('hash');
        const rows = document.querySelectorAll('#tableSandbox tbody tr');
        return hashEl && hashEl.value && hashEl.value.trim().length > 0 && rows.length > 0;
      },
      { timeout: 15_000, polling: 10 }
    );

    // 2. Ekstraksi instan seluruh baris (halaman 1..N) dalam 1 panggilan DataTables + filter awal Due Date <= hari ini
    const allRows = await extractAllTableRowsInstant(page);
    const today = getTodayDateOnly();
    const dueRows = allRows.filter(
      (r) => r.id && r.dueDateText && r.invoiceUrl && parseDdMmYyyy(r.dueDateText).getTime() <= today.getTime()
    );

    console.log(`[Challenge02-JS] Total baris: ${allRows.length} | Jatuh tempo (Due Date <= hari ini): ${dueRows.length}`);
    expect(dueRows.length).toBeGreaterThan(0);

    // 3. Download paralel + ROI Crop OCR paralel (Promise.all menjaga urutan tabel 100%)
    const processedRows = await Promise.all(
      dueRows.map(async (row) => {
        const parsed = await extractInvoiceFastWithFallback(scheduler, row.invoiceUrl);
        return { ...row, ...parsed };
      })
    );

    // 4. Bangun CSV di memori & upload langsung via Buffer (tanpa menunggu disk I/O sebelum stop timer!)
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

    // Simpan juga salinan CSV lokal setelah upload dipicu
    fs.mkdirSync(path.dirname(OUTPUT_CSV_PATH), { recursive: true });
    fs.writeFileSync(OUTPUT_CSV_PATH, csvContent, 'utf8');

    // 5. Verifikasi hasil lulus (CONGRATS!)
    const successContainer = page.locator('.success-container');
    await expect(successContainer).toBeVisible({ timeout: 15_000 });

    const badge = (await page.locator('.success-badge').innerText()).trim();
    const score = (await page.locator('.success-score').innerText()).trim();
    console.log('======================================================================');
    console.log(`[Challenge02-JS] STATUS : ${badge}`);
    console.log(`[Challenge02-JS] HASIL  : ${score}`);
    console.log('======================================================================');

    expect(badge.toUpperCase()).toBe('CONGRATS!');

    if (KEEP_OPEN) {
      console.log('[Challenge02-JS] Browser dibiarkan terbuka untuk screenshot. Tutup Chrome jika sudah selesai.');
      try {
        await page.waitForEvent('close', { timeout: 0 });
      } catch {
        // User menutup browser
      }
    }
  } finally {
    await scheduler.terminate();
  }
});
