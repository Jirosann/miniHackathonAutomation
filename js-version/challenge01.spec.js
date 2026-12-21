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
 * Reads GMAIL_USER from a local .env file (if present) without hardcoding personal credentials.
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
 * Generates unique timestamped sign-up credentials for each automated run.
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
 * Pre-loads all 50 rows from challenge.xlsx into memory before the Start timer begins.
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
 * Completes the "SIGN UP OR LOGIN" modal until the session is active BEFORE clicking Start.
 */
async function performAutoSignup(page) {
  const signUpOrLoginBtn = page.locator('button:visible').filter({ hasText: /^SIGN UP OR LOGIN$/i }).first();
  const startBtn = page.locator('button:visible').filter({ hasText: /^Start$/i }).first();
  await expect(startBtn).toBeVisible({ timeout: 25_000 });

  if ((await signUpOrLoginBtn.count()) === 0) {
    return;
  }

  const creds = generateSignupCredentials();
  console.log(`[Challenge01-JS] Auto-Signup with temporary account: ${creds.email}`);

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

  // Wait until the Sign-Up modal closes and the SIGN UP OR LOGIN button disappears (session active)
  await expect(signUpSubmitBtn).toBeHidden({ timeout: 20_000 });
  await expect(signUpOrLoginBtn).toBeHidden({ timeout: 20_000 });
  console.log('[Challenge01-JS] Auto-Signup succeeded! Session is active, ready to click Start.');
}

test('Challenge 01 - Auto-Signup & Ultra-Fast Dynamic Form (50 rows)', async ({ page }) => {
  // 1. Pre-load all 50 Excel rows into memory before opening the site / starting the timer
  const rows = readChallengeExcel(EXCEL_PATH);
  expect(rows.length).toBe(50);
  console.log(`[Challenge01-JS] Pre-loaded ${rows.length} rows from ${EXCEL_PATH}`);

  // Block only external fonts/analytics (DO NOT block CSS because the site hides decoy inputs via CSS)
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

  // 2. Complete Auto-Signup before clicking Start
  await performAutoSignup(page);

  // 3. Click Start via DOM (so the mouse cursor does not hover over the Round/Reset button)
  //    then execute the entire 50-row loop inside a single page.evaluate() (zero per-row IPC latency!)
  const startBtn = page.locator('button:visible').filter({ hasText: /^Start$/i }).first();
  await expect(startBtn).toBeVisible({ timeout: 10_000 });
  await page.mouse.move(10, 10);

  const labels = FIELD_DEFINITIONS.map((f) => f.label);
  const t0 = performance.now();

  const summary = await page.evaluate(
    async ({ allRows, fieldLabels }) => {
      const valueSetter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
      const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
      // MessageChannel micro-yield (avoids 4ms setTimeout clamp and 16.6ms rAF delay)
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

      // Wait for the first Submit button to appear after clicking Start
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
          throw new Error(`Active fields not found on row ${i + 1}`);
        }

        const values = allRows[i];
        for (let f = 0; f < fieldLabels.length; f++) {
          setNativeValue(active.inputs[f], values[f]);
        }

        handleRecaptchaIfPresent();
        const prevSubmit = active.submitBtn;
        const prevInputs = active.inputs;
        prevSubmit.click();

        // Strictly synchronize to the next round (or the final completion screen on row 50)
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

      // Wait for the final score line "Your success rate is 100% (350 out of 350 fields) in X seconds"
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
  console.log(`[Challenge01-JS] Wall-clock: ${elapsedSec} s | reCAPTCHA handled: ${summary.recaptchaHandled}x`);
  console.log(`[Challenge01-JS] WEBSITE SCORE: ${summary.scoreLine}`);
  console.log('======================================================================');

  expect(summary.scoreLine).toMatch(/100\s*%/i);

  if (KEEP_OPEN) {
    console.log('[Challenge01-JS] Browser left open for screenshots. Close Chrome when done.');
    try {
      await page.waitForEvent('close', { timeout: 0 });
    } catch {
      // User closed the browser
    }
  }
});
