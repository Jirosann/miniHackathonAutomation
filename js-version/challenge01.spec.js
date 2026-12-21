// @ts-check
const fs = require('fs');
const path = require('path');
const { test, expect } = require('@playwright/test');
const XLSX = require('xlsx');

const TARGET_URL = 'https://www.theautomationchallenge.com/';
const EXCEL_PATH = path.resolve(__dirname, '..', 'data01', 'challenge.xlsx');
const ENV_PATH = path.resolve(__dirname, '..', '.env');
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
 * Membaca GMAIL_USER dari file .env lokal (jika tersedia) tanpa hardcode data pribadi.
 */
function loadGmailUserFromEnv() {
  if (process.env.GMAIL_USER && process.env.GMAIL_USER.trim()) {
    return process.env.GMAIL_USER.trim();
  }
  if (!fs.existsSync(ENV_PATH)) {
    return '';
  }
  const lines = fs.readFileSync(ENV_PATH, 'utf8').split(/\r?\n/);
  for (const rawLine of lines) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    const eqIdx = line.indexOf('=');
    if (eqIdx === -1) continue;
    const key = line.slice(0, eqIdx).trim();
    const val = line.slice(eqIdx + 1).trim().replace(/^["']|["']$/g, '');
    if (key === 'GMAIL_USER' && val) {
      return val;
    }
  }
  return '';
}

/**
 * Membuat kredensial Sign Up unik berbasis timestamp untuk setiap sesi otomatis.
 */
function generateSignupCredentials() {
  const ts = Date.now();
  const gmailUser = loadGmailUserFromEnv();
  const email = gmailUser
    ? `${gmailUser.replace(/@gmail\.com$/i, '')}+${ts}@gmail.com`
    : `nabil.auto.${ts}@gmail.com`;
  return {
    firstName: 'Muhammad Nabil',
    lastName: 'Al Qadri',
    email,
    password: `AutoRun#${ts}`
  };
}

/**
 * Pre-load seluruh 50 baris dari challenge.xlsx ke memori sebelum timer Start berjalan.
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
      return FIELD_DEFINITIONS.map((f) => normalized[f.column] ?? '');
    })
    .filter((values) => values.some((v) => v.length > 0));
}

/**
 * Melakukan Auto-Signup di modal "SIGN UP OR LOGIN" sampai sesi aktif SEBELUM tombol Start diklik.
 */
async function performAutoSignup(page) {
  const signUpOrLoginBtn = page.locator('button:visible').filter({ hasText: /^SIGN UP OR LOGIN$/i }).first();
  const startBtn = page.locator('button:visible').filter({ hasText: /^Start$/i }).first();
  await expect(startBtn).toBeVisible({ timeout: 25_000 });

  if ((await signUpOrLoginBtn.count()) === 0) {
    return;
  }

  const creds = generateSignupCredentials();
  console.log(`[Challenge01-JS] Auto-Signup dengan akun sementara: ${creds.email}`);

  await signUpOrLoginBtn.click();

  const firstNameInput = page.locator('input[placeholder="First Name"]:visible').first();
  const lastNameInput = page.locator('input[placeholder="Last Name"]:visible').first();
  const emailInput = page.locator('input[type="email"]:visible').first();
  const passInput = page.locator('input[type="password"]:visible').first();
  const signUpSubmitBtn = page.locator('button:visible').filter({ hasText: /^SIGN UP$/i }).first();

  await expect(firstNameInput).toBeVisible({ timeout: 10_000 });
  await firstNameInput.fill(creds.firstName);
  await lastNameInput.fill(creds.lastName);
  await emailInput.fill(creds.email);
  await passInput.fill(creds.password);
  await signUpSubmitBtn.click();

  // Tunggu hingga modal Sign Up tertutup dan tombol SIGN UP OR LOGIN menghilang (sesi aktif)
  await expect(signUpSubmitBtn).toBeHidden({ timeout: 20_000 });
  await expect(signUpOrLoginBtn).toBeHidden({ timeout: 20_000 });
  console.log('[Challenge01-JS] Auto-Signup berhasil! Sesi aktif, siap klik Start.');
}

test('Challenge 01 - Auto-Signup & Ultra-Fast Dynamic Form (50 rows)', async ({ page }) => {
  // 1. Pre-load seluruh 50 baris Excel ke memori sebelum browser membuka situs / timer jalan
  const rows = readChallengeExcel(EXCEL_PATH);
  expect(rows.length).toBe(50);
  console.log(`[Challenge01-JS] Pre-loaded ${rows.length} baris dari ${EXCEL_PATH}`);

  // Blokir hanya font/analytics eksternal (JANGAN blokir CSS karena situs memakai CSS untuk menyembunyikan decoy input)
  await page.route('**/*', (route) => {
    const req = route.request();
    const type = req.resourceType();
    const url = req.url();
    if (
      type === 'font' ||
      url.includes('google-analytics') ||
      url.includes('googletagmanager') ||
      url.includes('fonts.googleapis.com') ||
      url.includes('fonts.gstatic.com') ||
      url.includes('hotjar') ||
      url.includes('intercom')
    ) {
      return route.abort();
    }
    return route.continue();
  });

  await page.goto(TARGET_URL, { waitUntil: 'domcontentloaded' });

  // 2. Selesaikan Auto-Signup sebelum klik Start
  await performAutoSignup(page);

  // 3. Klik Start via DOM click (agar kursor tidak hover di atas tombol Round/Reset)
  //    lalu jalankan seluruh loop 50 baris di dalam satu page.evaluate() (nol latensi IPC per field!)
  const startBtn = page.locator('button:visible').filter({ hasText: /^Start$/i }).first();
  await expect(startBtn).toBeVisible({ timeout: 10_000 });
  await page.mouse.move(10, 10);

  const labels = FIELD_DEFINITIONS.map((f) => f.label);
  const t0 = performance.now();

  const summary = await page.evaluate(
    async ({ allRows, fieldLabels }) => {
      const valueSetter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
      const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
      // MessageChannel micro-yield (tanpa 4ms clamp setTimeout & tanpa 16.6ms delay rAF) -> sub-detik!
      const yieldChannel = new MessageChannel();
      const fastYield = () =>
        new Promise((resolve) => {
          yieldChannel.port1.onmessage = () => resolve();
          yieldChannel.port2.postMessage(null);
        });

      const isVisible = (el) => {
        if (!el) return false;
        const s = window.getComputedStyle(el);
        if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
        const r = el.getBoundingClientRect();
        return r.width > 0 && r.height > 0;
      };

      const startEl = Array.from(document.querySelectorAll('button')).find(
        (b) => isVisible(b) && (b.innerText || '').trim().toLowerCase() === 'start'
      );
      if (startEl) startEl.click();

      const inPopup = (el) => !!el.closest('.Popup');

      const findVisibleRecaptchaButton = () => {
        const pres = Array.from(document.querySelectorAll('button')).find(
          (b) => isVisible(b) && !b.dataset.ch1RecaptchaClicked && (b.textContent || '').trim().toLowerCase() === 'presentation'
        );
        if (pres) return pres;
        const popups = Array.from(document.querySelectorAll('.Popup')).filter(isVisible);
        for (const p of popups) {
          const txt = (p.innerText || '').toLowerCase();
          const hasImg = !!p.querySelector('img[src*="ReCaptcha"], img[src*="recaptcha"]');
          if (txt.includes('recaptcha') || txt.includes('not a robot') || hasImg) {
            const btn = Array.from(p.querySelectorAll('button')).find(
              (b) => isVisible(b) && !b.dataset.ch1RecaptchaClicked && (b.textContent || '').trim().toLowerCase() !== 'check'
            );
            if (btn) return btn;
          }
        }
        return null;
      };

      let recaptchaHandled = 0;

      const handleRecaptchaIfPresent = () => {
        const btn = findVisibleRecaptchaButton();
        if (!btn) return false;
        btn.dataset.ch1RecaptchaClicked = '1';
        btn.click();
        recaptchaHandled++;
        return true;
      };

      const findActiveFieldsAndSubmit = () => {
        const visibleInputs = Array.from(document.querySelectorAll('input')).filter(
          (i) =>
            isVisible(i) &&
            !inPopup(i) &&
            !i.disabled &&
            i.type !== 'password' &&
            i.type !== 'email' &&
            i.type !== 'hidden' &&
            i.type !== 'checkbox'
        );
        const visibleLabels = Array.from(document.querySelectorAll('div.content, label')).filter(
          (el) => isVisible(el) && !inPopup(el)
        );
        const submitBtn =
          Array.from(document.querySelectorAll('button')).find(
            (b) => isVisible(b) && !inPopup(b) && (b.innerText || '').trim().toLowerCase() === 'submit'
          ) || null;

        if (!submitBtn || visibleInputs.length < fieldLabels.length) return null;

        const used = new Set();
        const inputs = [];

        for (const lbl of fieldLabels) {
          const labelEl = visibleLabels.find((el) => (el.textContent || '').trim() === lbl);
          if (!labelEl) return null;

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

          if (!matched) return null;
          used.add(matched);
          inputs.push(matched);
        }

        return { inputs, submitBtn };
      };

      const setNativeValue = (input, val) => {
        input.focus();
        valueSetter.call(input, val);
        input.dispatchEvent(new Event('input', { bubbles: true }));
        input.dispatchEvent(new Event('change', { bubbles: true }));
        input.dispatchEvent(new Event('blur', { bubbles: true }));
      };

      // Tunggu tombol Submit pertama tampil setelah klik Start
      const startDeadline = performance.now() + 15_000;
      while (performance.now() < startDeadline && !findActiveFieldsAndSubmit()) {
        await fastYield();
      }

      const totalRows = allRows.length;

      for (let i = 0; i < totalRows; i++) {
        handleRecaptchaIfPresent();

        let active = null;
        const waitFieldsDeadline = performance.now() + 10_000;
        while (performance.now() < waitFieldsDeadline) {
          handleRecaptchaIfPresent();
          active = findActiveFieldsAndSubmit();
          if (active) break;
          await fastYield();
        }
        if (!active) {
          throw new Error(`Field aktif tidak ditemukan pada baris ${i + 1}`);
        }

        const values = allRows[i];
        for (let f = 0; f < fieldLabels.length; f++) {
          setNativeValue(active.inputs[f], values[f]);
        }

        handleRecaptchaIfPresent();
        const prevSubmit = active.submitBtn;
        const prevInputs = active.inputs;
        prevSubmit.click();

        // Sinkronisasi ketat ke round berikutnya (atau layar hasil pada baris ke-50)
        const submitted = i + 1;
        const expectedNext = `round ${submitted + 1} of ${totalRows}`;
        const advanceDeadline = performance.now() + 15_000;

        while (performance.now() < advanceDeadline) {
          handleRecaptchaIfPresent();
          const buttons = Array.from(document.querySelectorAll('button')).filter(isVisible);

          if (submitted < totalRows) {
            const roundUpdated = buttons.some((b) => (b.innerText || '').trim().toLowerCase() === expectedNext);
            const inputsReset = prevInputs.every((inp) => !isVisible(inp) || inp.value === '');
            if (roundUpdated || inputsReset) {
              break;
            }
          } else {
            const hasSubmit = buttons.some((b) => (b.innerText || '').trim().toLowerCase() === 'submit');
            const bodyTxt = (document.body.innerText || '').toLowerCase();
            if (!hasSubmit || bodyTxt.includes('your success rate is')) {
              break;
            }
          }
          await fastYield();
        }
      }

      // Tunggu teks skor akhir "Your success rate is 100% (350 out of 350 fields) in X seconds" muncul
      const endDeadline = performance.now() + 10_000;
      let scoreLine = '';
      while (performance.now() < endDeadline) {
        handleRecaptchaIfPresent();
        const txt = document.body.innerText || '';
        const match = txt.match(/Your success rate is[^\n]+/i);
        if (match) {
          scoreLine = match[0].trim();
          break;
        }
        await sleep(30);
      }

      return {
        recaptchaHandled,
        scoreLine,
        resultText: (document.body.innerText || '').slice(0, 1200)
      };
    },
    { allRows: rows, fieldLabels: labels }
  );

  const elapsedSec = ((performance.now() - t0) / 1000).toFixed(3);
  console.log('======================================================================');
  console.log(`[Challenge01-JS] Wall-clock: ${elapsedSec} s | reCAPTCHA ditangani: ${summary.recaptchaHandled}x`);
  console.log(`[Challenge01-JS] WEBSITE SCORE: ${summary.scoreLine}`);
  console.log('======================================================================');

  expect(summary.scoreLine).toMatch(/100\s*%/i);

  if (KEEP_OPEN) {
    console.log('[Challenge01-JS] Browser dibiarkan terbuka untuk screenshot. Tutup Chrome jika sudah selesai.');
    try {
      await page.waitForEvent('close', { timeout: 0 });
    } catch {
      // User menutup browser
    }
  }
});
