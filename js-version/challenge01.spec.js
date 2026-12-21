// @ts-check
const path = require('path');
const { test, expect } = require('@playwright/test');
const XLSX = require('xlsx');

const TARGET_URL = 'https://www.theautomationchallenge.com/';
const EXCEL_PATH = path.resolve(__dirname, '..', 'data01', 'challenge.xlsx');

// Opsional: set env var CH01_EMAIL & CH01_PASSWORD untuk login otomatis.
// Jika kosong, skrip akan menunggu Anda login manual di Chrome lalu otomatis menjalankan challenge.
const LOGIN_EMAIL = process.env.CH01_EMAIL || '';
const LOGIN_PASSWORD = process.env.CH01_PASSWORD || '';
const KEEP_OPEN = process.env.KEEP_OPEN !== 'false';

const FIELD_DEFINITIONS = [
  { label: 'Company Name', column: 'company_name' },
  { label: 'Address', column: 'company_address' },
  { label: 'EIN', column: 'employer_identification_number' },
  { label: 'Sector', column: 'sector' },
  { label: 'Automation Tool', column: 'automation_tool' },
  { label: 'Annual Saving', column: 'annual_automation_saving' },
  { label: 'Date', column: 'date_of_first_project' }
];

/**
 * Membaca seluruh baris dari challenge.xlsx menggunakan SheetJS dengan format tampilan asli
 * (raw: false) agar simbol mata uang ($) dan format tanggal (dd/MM/yyyy) tidak berubah.
 */
function readChallengeExcel(filePath) {
  const workbook = XLSX.readFile(filePath, { raw: false });
  const firstSheet = workbook.Sheets[workbook.SheetNames[0]];
  const rawRows = XLSX.utils.sheet_to_json(firstSheet, { raw: false, defval: '' });

  return rawRows
    .map((row) => {
      const normalized = {};
      for (const [key, value] of Object.entries(row)) {
        normalized[key.trim().toLowerCase()] = String(value ?? '').trim();
      }
      return normalized;
    })
    .filter((row) => Object.values(row).some((v) => v.length > 0));
}

/**
 * Helper untuk mendeteksi dan menutup pop-up simulasi reCAPTCHA khas theautomationchallenge.com
 * (Bubble Popup berisi gambar ReCaptcha.PNG & tombol "presentation").
 */
async function handleRecaptchaPopupIfPresent(page) {
  const clicked = await page.evaluate(() => {
    const isVisible = (el) => {
      if (!el) return false;
      const s = window.getComputedStyle(el);
      if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    };

    // 1. Cek tombol simulasi "presentation" yang sedang visible
    const presBtn = Array.from(document.querySelectorAll('button')).find(
      (b) => isVisible(b) && (b.textContent || '').trim().toLowerCase() === 'presentation'
    );
    if (presBtn) {
      presBtn.click();
      return true;
    }

    // 2. Fallback: cek tombol di dalam .Popup yang berisi teks/gambar reCAPTCHA
    const popups = Array.from(document.querySelectorAll('.Popup')).filter(isVisible);
    for (const p of popups) {
      const txt = (p.innerText || '').toLowerCase();
      const hasImg = !!p.querySelector('img[src*="ReCaptcha"], img[src*="recaptcha"]');
      if (txt.includes('recaptcha') || txt.includes('not a robot') || hasImg) {
        const btn = Array.from(p.querySelectorAll('button')).find(isVisible);
        if (btn) {
          btn.click();
          return true;
        }
      }
    }
    return false;
  });

  if (clicked) {
    console.log('[Challenge01-JS] Pop-up simulasi reCAPTCHA terdeteksi -> klik otomatis, menunggu animasi selesai...');
    await page.waitForFunction(
      () => {
        const isVisible = (el) => {
          if (!el) return false;
          const s = window.getComputedStyle(el);
          if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.height > 0;
        };
        const popups = Array.from(document.querySelectorAll('.Popup')).filter((p) => {
          if (!isVisible(p)) return false;
          const txt = (p.innerText || '').toLowerCase();
          const hasImg = !!p.querySelector('img[src*="ReCaptcha"], img[src*="recaptcha"]');
          return txt.includes('recaptcha') || txt.includes('not a robot') || hasImg;
        });
        return popups.length === 0;
      },
      { timeout: 10_000, polling: 50 }
    );
    console.log('[Challenge01-JS] Pop-up simulasi reCAPTCHA berhasil ditutup.');
    return true;
  }
  return false;
}

/**
 * Menandai 7 elemen <input> yang sedang visible dengan atribut sementara berdasarkan teks label
 * visible yang berelasi (tanpa locator statis id/name/class), sehingga aman terhadap layout acak.
 */
async function tagActiveDynamicInputs(page, labels) {
  await page.waitForFunction(
    (targetLabels) => {
      const isVisible = (el) => {
        if (!el) return false;
        const s = window.getComputedStyle(el);
        if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
        const r = el.getBoundingClientRect();
        return r.width > 0 && r.height > 0;
      };
      const inPopup = (el) => !!el.closest('.Popup');

      // Bersihkan penanda sebelumnya
      document.querySelectorAll('input[data-ch1-label]').forEach((el) => el.removeAttribute('data-ch1-label'));

      const visibleInputs = Array.from(document.querySelectorAll('input')).filter(
        (i) =>
          isVisible(i) &&
          !inPopup(i) &&
          i.type !== 'password' &&
          i.type !== 'email' &&
          i.type !== 'hidden' &&
          i.type !== 'checkbox'
      );
      const visibleLabels = Array.from(document.querySelectorAll('div.content, label')).filter(
        (el) => isVisible(el) && !inPopup(el)
      );

      const used = new Set();
      let matchedCount = 0;

      for (const lbl of targetLabels) {
        const labelEl = visibleLabels.find((el) => (el.textContent || '').trim() === lbl);
        if (!labelEl) continue;

        let matched = null;
        let cur = labelEl.parentElement;
        for (let depth = 0; depth < 6 && cur; depth++) {
          const inside = visibleInputs.filter((i) => cur.contains(i) && !used.has(i));
          if (inside.length === 1) {
            matched = inside[0];
            break;
          }
          if (inside.length > 1) {
            const lr = labelEl.getBoundingClientRect();
            const lcx = lr.left + lr.width / 2;
            const lcy = lr.top + lr.height / 2;
            let best = null;
            let bestDist = Infinity;
            for (const inp of inside) {
              const ir = inp.getBoundingClientRect();
              const dx = ir.left + ir.width / 2 - lcx;
              const dy = ir.top + ir.height / 2 - lcy;
              const d = dx * dx + dy * dy;
              if (d < bestDist) {
                bestDist = d;
                best = inp;
              }
            }
            matched = best;
            break;
          }
          cur = cur.parentElement;
        }

        if (!matched) {
          const lr = labelEl.getBoundingClientRect();
          const lcx = lr.left + lr.width / 2;
          const lcy = lr.top + lr.height / 2;
          let best = null;
          let bestDist = Infinity;
          for (const inp of visibleInputs) {
            if (used.has(inp)) continue;
            const ir = inp.getBoundingClientRect();
            const dx = ir.left + ir.width / 2 - lcx;
            const dy = ir.top + ir.height / 2 - lcy;
            const d = dx * dx + dy * dy;
            if (d < bestDist) {
              bestDist = d;
              best = inp;
            }
          }
          matched = best;
        }

        if (matched) {
          used.add(matched);
          matched.setAttribute('data-ch1-label', lbl);
          matchedCount++;
        }
      }

      const submitBtn = Array.from(document.querySelectorAll('button')).find(
        (b) => isVisible(b) && !inPopup(b) && (b.innerText || '').trim().toLowerCase() === 'submit'
      );

      return matchedCount === targetLabels.length && !!submitBtn;
    },
    labels,
    { timeout: 15_000, polling: 25 }
  );
}

/**
 * Menunggu tombol progress berpindah dari "Round N of 50" ke "Round (N+1) of 50",
 * atau layar selesai muncul setelah baris ke-50, sambil menangani pop-up reCAPTCHA jika muncul.
 */
async function waitForRoundAdvance(page, submittedRowNumber, totalRows) {
  const nextRound = submittedRowNumber + 1;
  const deadline = Date.now() + 15_000;

  while (Date.now() < deadline) {
    await handleRecaptchaPopupIfPresent(page);

    const advanced = await page.evaluate(
      ({ submitted, next, total }) => {
        const isVisible = (el) => {
          if (!el) return false;
          const s = window.getComputedStyle(el);
          if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.height > 0;
        };
        const buttons = Array.from(document.querySelectorAll('button')).filter(isVisible);

        if (submitted < total) {
          const expected = `round ${next} of ${total}`;
          if (buttons.some((b) => (b.innerText || '').trim().toLowerCase() === expected)) return true;
          const legacy = `round ${submitted}`;
          if (buttons.some((b) => (b.innerText || '').trim().toLowerCase() === legacy)) return true;
          return false;
        }

        const hasSubmit = buttons.some((b) => (b.innerText || '').trim().toLowerCase() === 'submit');
        if (!hasSubmit) return true;
        const bodyTxt = (document.body.innerText || '').toLowerCase();
        return (
          bodyTxt.includes('success rate') ||
          bodyTxt.includes('congrat') ||
          bodyTxt.includes('certificate') ||
          bodyTxt.includes('try again')
        );
      },
      { submitted: submittedRowNumber, next: nextRound, total: totalRows }
    );

    if (advanced) {
      await handleRecaptchaPopupIfPresent(page);
      return;
    }

    await new Promise((r) => setTimeout(r, 25));
  }

  throw new Error(`Timeout menunggu perpindahan round setelah baris ke-${submittedRowNumber}`);
}

async function ensureLoggedInAndStart(page) {
  const submitVisible = page.locator('button:visible').filter({ hasText: /^Submit$/i });
  const startBtn = page.locator('button:visible').filter({ hasText: /^Start$/i });
  const signUpOrLoginBtn = page.locator('button:visible').filter({ hasText: /^SIGN UP OR LOGIN$/i });

  await expect(startBtn.or(submitVisible).first()).toBeVisible({ timeout: 20_000 });
  if ((await submitVisible.count()) > 0) return;

  // Auto-login jika kredensial tersedia
  if ((await signUpOrLoginBtn.count()) > 0 && LOGIN_EMAIL && LOGIN_PASSWORD) {
    await signUpOrLoginBtn.first().click();
    await submitLoginModal(page);
  }

  // Klik Start
  await startBtn.first().click();

  // Cek apakah langsung mulai (Submit tampil) atau muncul modal Sign up / OR LOGIN
  const orLoginBtn = page.locator('button:visible').filter({ hasText: /^OR LOGIN$/i });
  const loginBtn = page.locator('button:visible').filter({ hasText: /^LOG IN$/i });

  try {
    await submitVisible.or(orLoginBtn).or(loginBtn).first().waitFor({ state: 'visible', timeout: 4_000 });
  } catch {
    // lanjut cek kondisi
  }

  if ((await submitVisible.count()) === 0 && ((await orLoginBtn.count()) > 0 || (await loginBtn.count()) > 0)) {
    if (LOGIN_EMAIL && LOGIN_PASSWORD) {
      await submitLoginModal(page);
    } else {
      console.log('======================================================================');
      console.log('[Challenge01-JS] Website membutuhkan Login/Sign Up sebelum timer Start berjalan.');
      console.log('[Challenge01-JS] Silakan login di jendela Chrome yang terbuka (batas tunggu 3 menit).');
      console.log('[Challenge01-JS] Atau set env var CH01_EMAIL & CH01_PASSWORD untuk login otomatis.');
      console.log('======================================================================');

      await page.waitForFunction(
        () => {
          const isVisible = (el) => {
            if (!el) return false;
            const s = window.getComputedStyle(el);
            if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
            const r = el.getBoundingClientRect();
            return r.width > 0 && r.height > 0;
          };
          const texts = Array.from(document.querySelectorAll('button'))
            .filter(isVisible)
            .map((b) => (b.innerText || '').trim().toLowerCase());
          if (texts.includes('submit')) return true;
          return !texts.includes('sign up or login') && !texts.includes('or login') && !texts.includes('log in') && !texts.includes('sign up');
        },
        { timeout: 3 * 60 * 1000, polling: 200 }
      );
    }

    if ((await submitVisible.count()) === 0) {
      await startBtn.first().click();
    }
  }

  await expect(submitVisible.first()).toBeVisible({ timeout: 20_000 });
  console.log('[Challenge01-JS] Challenge dimulai! Timer aktif, memproses 50 baris data...');
}

async function submitLoginModal(page) {
  const orLoginBtn = page.locator('button:visible').filter({ hasText: /^OR LOGIN$/i });
  if ((await orLoginBtn.count()) > 0) {
    await orLoginBtn.first().click();
  }
  const loginBtn = page.locator('button:visible').filter({ hasText: /^LOG IN$/i }).first();
  await expect(loginBtn).toBeVisible({ timeout: 10_000 });

  await page.locator('input[type="email"]:visible').first().fill(LOGIN_EMAIL);
  await page.locator('input[type="password"]:visible').first().fill(LOGIN_PASSWORD);
  await loginBtn.click();

  await expect(loginBtn).toBeHidden({ timeout: 15_000 });
}

test('Challenge 01 - Dynamic Form Automation (50 rows)', async ({ page }) => {
  const rows = readChallengeExcel(EXCEL_PATH);
  expect(rows.length).toBeGreaterThan(0);
  console.log(`[Challenge01-JS] Berhasil membaca ${rows.length} baris dari ${EXCEL_PATH}`);

  await page.goto(TARGET_URL, { waitUntil: 'domcontentloaded' });
  await ensureLoggedInAndStart(page);

  const labels = FIELD_DEFINITIONS.map((f) => f.label);

  for (let i = 0; i < rows.length; i++) {
    const row = rows[i];
    const rowNum = i + 1;

    await handleRecaptchaPopupIfPresent(page);
    await tagActiveDynamicInputs(page, labels);

    // Isi ketujuh field menggunakan Playwright locator.fill() yang sangat cepat & memicu event native
    for (const field of FIELD_DEFINITIONS) {
      const value = row[field.column] ?? '';
      const input = page.locator(`input[data-ch1-label="${field.label}"]:visible`).first();
      await input.fill(value);
    }

    await handleRecaptchaPopupIfPresent(page);
    const submitBtn = page.locator('button:visible').filter({ hasText: /^Submit$/i }).first();
    await submitBtn.click();

    await waitForRoundAdvance(page, rowNum, rows.length);
  }

  console.log(`[Challenge01-JS] Selesai memproses seluruh ${rows.length} baris data!`);

  if (KEEP_OPEN) {
    console.log('[Challenge01-JS] Browser dibiarkan terbuka untuk screenshot. Tutup tab/jendela Chrome jika sudah selesai.');
    try {
      await page.waitForEvent('close', { timeout: 0 });
    } catch {
      // User menutup browser
    }
  }
});
