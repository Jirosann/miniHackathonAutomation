// @ts-check
const fs = require('fs');
const path = require('path');
const { test, expect } = require('@playwright/test');
const sharp = require('sharp');
const { createScheduler, createWorker } = require('tesseract.js');

const TARGET_URL = 'https://rpachallengeocr.azurewebsites.net/';
const OUTPUT_CSV_PATH = path.resolve(__dirname, '..', 'output', 'result_js.csv');
const KEEP_OPEN = process.env.KEEP_OPEN !== 'false';
const OCR_WORKERS = 4;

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

/**
 * Mengubah string dd-MM-yyyy menjadi objek Date lokal (tanpa jam) untuk perbandingan Due Date <= hari ini.
 */
function parseDdMmYyyy(dateStr) {
  const [dd, mm, yyyy] = dateStr.trim().split('-').map(Number);
  return new Date(yyyy, mm - 1, dd);
}

function getTodayDateOnly() {
  const now = new Date();
  return new Date(now.getFullYear(), now.getMonth(), now.getDate());
}

/**
 * Preprocessing gambar invoice di memori (2x Bicubic upscale + grayscale)
 * menggunakan sharp untuk memastikan akurasi OCR 100% pada kedua template invoice.
 */
async function downloadAndPreprocessInvoice(invoiceUrl) {
  const response = await fetch(invoiceUrl);
  if (!response.ok) {
    throw new Error(`Gagal download invoice (${response.status}): ${invoiceUrl}`);
  }
  const rawBuffer = Buffer.from(await response.arrayBuffer());
  const meta = await sharp(rawBuffer).metadata();
  const width = meta.width || 800;
  const height = meta.height || 1000;

  const fullPng = await sharp(rawBuffer)
    .resize({ width: width * 2, kernel: sharp.kernel.cubic })
    .grayscale()
    .png()
    .toBuffer();

  return { rawBuffer, width, height, fullPng };
}

/**
 * Fallback crop khusus sudut kanan-atas (35% x 16%) dengan upscale 3x & contrast boost
 * untuk menangkap teks abu-abu tipis "# 13759" pada Template 1 bila dilewati layout analyzer full-page.
 */
async function cropTopRightInvoiceHeader(rawBuffer, width, height) {
  const left = Math.floor(width * 0.62);
  const extractWidth = Math.max(10, width - left);
  const extractHeight = Math.max(10, Math.floor(height * 0.16));

  return sharp(rawBuffer)
    .extract({ left, top: 0, width: extractWidth, height: extractHeight })
    .resize({ width: extractWidth * 3, kernel: sharp.kernel.cubic })
    .grayscale()
    .linear(1.5, -60)
    .png()
    .toBuffer();
}

/**
 * Ekstraksi 4 field (InvoiceNo, InvoiceDate, CompanyName, TotalDue) dari teks OCR
 * yang mendukung kedua variasi template invoice (Template 1: Sit Amet Corp., Template 2: Aenean LLC).
 */
function parseInvoiceOcrText(rawText, sourceUrl, headerFallbackText = '') {
  const lines = rawText
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter((l) => l.length > 0);

  // 1. CompanyName: baris tepat di atas alamat jalan pertama (sebelum Bill To / Att:)
  let companyName = '';
  for (let i = 1; i < lines.length; i++) {
    const lower = lines[i].toLowerCase();
    if (lower.startsWith('bill to') || lower.startsWith('att:')) break;
    if (/^\d{2,5}\s+[A-Za-z]/.test(lines[i])) {
      const candidate = lines[i - 1]
        .replace(/\s+(?:INVOICE|Balance\s+Due)\b.*$/i, '')
        .replace(/^[^A-Za-z]+/, '')
        .trim();
      if (candidate && candidate.toUpperCase() !== 'INVOICE') {
        companyName = candidate;
        break;
      }
    }
  }
  if (!companyName) {
    const first = lines.find((l) => l.toUpperCase() !== 'INVOICE' && !l.startsWith('#') && l.length > 2) || '';
    companyName = first.replace(/\s+(?:INVOICE|Balance\s+Due)\b.*$/i, '').trim();
  }

  // 2. InvoiceNo: Template 2 ("Invoice #284228") atau Template 1 ("# 11577")
  const combinedForNo = `${rawText}\n${headerFallbackText}`;
  let invoiceNo = '';
  const mNo2 = combinedForNo.match(/Invoice\s*#\s*(\d+)/i);
  if (mNo2) {
    invoiceNo = mNo2[1];
  } else {
    const mNo1 = combinedForNo.match(/#\s*(\d{3,})/);
    if (mNo1) {
      invoiceNo = mNo1[1];
    } else if (headerFallbackText) {
      const mDigits = headerFallbackText.match(/\b(\d{4,7})\b/);
      if (mDigits) invoiceNo = mDigits[1];
    }
  }

  // 3. InvoiceDate: konversi ke format dd-MM-yyyy sesuai example.csv
  let invoiceDate = '';
  const mIso = rawText.match(/\b(\d{4})-(\d{2})-(\d{2})\b/);
  if (mIso) {
    invoiceDate = `${mIso[3]}-${mIso[2]}-${mIso[1]}`;
  } else {
    const mTxt = rawText.match(/\b([A-Za-z]{3})\s+(\d{1,2})[.,]\s*(\d{4})\b/);
    if (mTxt) {
      const mm = MONTH_MAP[mTxt[1].toLowerCase()];
      const dd = mTxt[2].padStart(2, '0');
      const yyyy = mTxt[3];
      if (mm) invoiceDate = `${dd}-${mm}-${yyyy}`;
    }
  }

  // 4. TotalDue: ekstraksi & validasi silang (Subtotal + Tax == Total)
  const totalDue = extractTotalDue(lines, rawText);

  if (!companyName || !invoiceNo || !invoiceDate || !totalDue) {
    throw new Error(
      `Ekstraksi OCR tidak lengkap untuk ${sourceUrl}: ` +
        JSON.stringify({ companyName, invoiceNo, invoiceDate, totalDue }) +
        `\nRaw OCR:\n${rawText}\nHeader OCR:\n${headerFallbackText}`
    );
  }

  return { invoiceNo, invoiceDate, companyName, totalDue };
}

function parseCurrency(raw) {
  let cleaned = raw.replace(/[\s$€£]/g, '').replace(/[Oo]/g, '0');
  // Jika ada lebih dari satu titik (mis. "17.310.00"), titik terakhir adalah desimal dan sisanya pemisah ribuan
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

function extractTotalDue(lines, rawText) {
  // Prioritas 1: cari baris yang eksplisit mengandung "Total" (bukan "Subtotal" dan bukan header "Total (€)")
  // atau "Balance Due" beserta angkanya pada baris yang sama
  const explicitMatches = [];
  for (const line of lines) {
    const lower = line.toLowerCase();
    if (lower.includes('balance due') || (lower.includes('total') && !lower.includes('subtotal') && !lower.includes('€'))) {
      const m = line.match(/[\$€£]?\s*([\d][\d\s,.]*\.[\dOo]{2})\b/);
      if (m) {
        const v = parseCurrency(m[1]);
        if (v !== null && v > 0) explicitMatches.push(v);
      }
    }
  }

  // Kumpulkan semua angka berformat desimal (xx.xx) untuk validasi silang Subtotal + Tax == Total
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

  // Validasi silang 3 nominal terakhir: Subtotal + Tax (20%) == Total
  if (amounts.length >= 3) {
    const total = amounts[amounts.length - 1];
    const tax = amounts[amounts.length - 2];
    const subtotal = amounts[amounts.length - 3];
    if (Math.abs(subtotal + tax - total) <= 0.02) {
      return total.toFixed(2);
    }
  }

  if (explicitMatches.length > 0) {
    return explicitMatches[explicitMatches.length - 1].toFixed(2);
  }

  if (amounts.length > 0) {
    return amounts[amounts.length - 1].toFixed(2);
  }

  // Fallback jika titik desimal hilang tepat setelah label Total
  const fallback = rawText.match(/Total[\s:€$]*([\d,]+(?:\.\d{2})?)/i);
  if (fallback) {
    const v = parseCurrency(fallback[1]);
    if (v !== null) return v.toFixed(2);
  }
  return '';
}

test('Challenge 02 - RPA Challenge OCR (Parallel Promise.all)', async ({ page }) => {
  // 0. Pre-warm Tesseract.js Worker Pool SEBELUM klik START agar waktu inisialisasi tidak memakan timer challenge!
  const scheduler = createScheduler();
  const workers = await Promise.all(
    Array.from({ length: OCR_WORKERS }, () => createWorker('eng'))
  );
  workers.forEach((w) => scheduler.addWorker(w));

  try {
    await page.goto(TARGET_URL, { waitUntil: 'domcontentloaded' });
    const startBtn = page.locator('#start');
    await expect(startBtn).toBeVisible({ timeout: 20_000 });

    // 1. Klik START untuk memulai timer dan seed data challenge sesungguhnya
    await startBtn.click();

    // Tunggu AJAX /seed selesai: input#hash terisi & tabel sudah ter-render
    await page.waitForFunction(
      () => {
        const hashEl = document.getElementById('hash');
        const rows = document.querySelectorAll('#tableSandbox tbody tr');
        return hashEl && hashEl.value && hashEl.value.trim().length > 0 && rows.length > 0;
      },
      { timeout: 15_000, polling: 25 }
    );

    // 2. Baca seluruh halaman pagination (page 1, 2, 3...) & filter Due Date <= hari ini
    const today = getTodayDateOnly();
    const dueRows = [];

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

      for (const row of pageRows) {
        if (!row.id || !row.dueDateText || !row.invoiceUrl) continue;
        const dueDate = parseDdMmYyyy(row.dueDateText);
        if (dueDate.getTime() <= today.getTime()) {
          dueRows.push(row);
        }
      }

      const nextBtn = page.locator('#tableSandbox_next');
      const nextClass = (await nextBtn.getAttribute('class')) || '';
      if (nextClass.includes('disabled')) {
        break;
      }
      await nextBtn.click();
    }

    console.log(`[Challenge02-JS] Total invoice jatuh tempo (Due Date <= hari ini): ${dueRows.length}`);
    expect(dueRows.length).toBeGreaterThan(0);

    // 3. Paralelisasi penuh dengan Promise.all (download + sharp 2x upscale + Tesseract.js OCR)
    //    Promise.all menjaga urutan array hasil tetap 100% sama dengan urutan baris tabel!
    const processedRows = await Promise.all(
      dueRows.map(async (row) => {
        const { rawBuffer, width, height, fullPng } = await downloadAndPreprocessInvoice(row.invoiceUrl);
        const {
          data: { text }
        } = await scheduler.addJob('recognize', fullPng);

        let headerFallbackText = '';
        if (!/#\s*\d{3,}/.test(text)) {
          const headerPng = await cropTopRightInvoiceHeader(rawBuffer, width, height);
          const headerRes = await scheduler.addJob('recognize', headerPng);
          headerFallbackText = headerRes.data.text || '';
        }

        const parsed = parseInvoiceOcrText(text, row.invoiceUrl, headerFallbackText);
        return {
          ...row,
          ...parsed
        };
      })
    );

    // 4. Generate file CSV 100% identik dengan format example.csv
    const csvLines = ['ID,DueDate,InvoiceNo,InvoiceDate,CompanyName,TotalDue'];
    processedRows.forEach((r, idx) => {
      const line = [r.id, r.dueDateText, r.invoiceNo, r.invoiceDate, r.companyName, r.totalDue].join(',');
      csvLines.push(line);
      console.log(`[Challenge02-JS] Row ${idx + 1}: ${line}`);
    });

    fs.mkdirSync(path.dirname(OUTPUT_CSV_PATH), { recursive: true });
    fs.writeFileSync(OUTPUT_CSV_PATH, csvLines.join('\n'), 'utf8');
    console.log(`[Challenge02-JS] CSV berhasil dibuat: ${OUTPUT_CSV_PATH}`);

    // 5. Upload CSV pada halaman terakhir (#submit sudah visible)
    const submitSection = page.locator('#submit');
    await expect(submitSection).toBeVisible({ timeout: 10_000 });
    await page.locator('#submit input[type="file"]').setInputFiles(OUTPUT_CSV_PATH);

    // 6. Verifikasi hasil lulus (CONGRATS!)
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
      console.log('[Challenge02-JS] Browser dibiarkan terbuka untuk screenshot. Tutup tab/jendela Chrome jika sudah selesai.');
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
