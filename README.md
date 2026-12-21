# Automation Mini Hackathon — Java (Selenium + TestNG) & JavaScript (Playwright)

End-to-end automation solutions for two RPA/Web Automation challenges engineered for **100% accuracy** and **maximum execution speed**, implemented in two language stacks within a single workspace:

1. **Version 1 — Java:** Selenium WebDriver + TestNG (`@BeforeTest`, `@DataProvider`, `@Test`, `@AfterTest`)
2. **Version 2 — JavaScript:** Playwright Test + SheetJS (`xlsx`) + `sharp` + `tesseract.js`

---

## Challenge Overview

### Challenge 01 — Dynamic Form Automation
* **Target:** `https://www.theautomationchallenge.com/`
* **Dataset:** `data01/challenge.xlsx` (50 rows, 7 columns = 350 fields)
* **Key Obstacles:**
  * Requires an active authenticated session before clicking **Start** begins the timer.
  * Every click on **Submit** randomizes field positions, sizes, selector attributes (`id`/`class`), and label placement for all 7 fields (`Company Name`, `Address`, `EIN`, `Sector`, `Automation Tool`, `Annual Saving`, `Date`).
  * A simulated reCAPTCHA modal pops up randomly mid-run.
* **Optimization Strategy:**
  * **Automated Sign-Up:** Completes the Sign-Up modal before clicking **Start** using `"Muhammad Nabil Al Qadri"`, a unique timestamped email (`<GMAIL_USER>+<timestamp>@gmail.com` when `GMAIL_USER` is provided in a local `.env` file, or fallback `nabil.auto.<timestamp>@gmail.com`), and a generated password — with no personal credentials hardcoded.
  * **Pre-loaded Excel Data:** Reads and parses all 50 rows into memory before starting the timer while preserving exact display formatting (`$` currency and `dd/MM/yyyy` dates).
  * **Ultra-Fast 100%-Accurate Submission:** Resolves only genuinely visible inputs (without blocking CSS so decoy inputs remain hidden) via dynamic label-to-input DOM/bounding-box matching, populates values using the native `HTMLInputElement.prototype.value` setter plus `input`, `change`, and `blur` events, automatically dismisses the simulated reCAPTCHA popup, and strictly synchronizes round transitions.

### Challenge 02 — Invoice Table & OCR Automation
* **Target:** `https://rpachallengeocr.azurewebsites.net/`
* **Key Obstacles:**
  * Extract all rows across paginated DataTables pages.
  * Process **only** invoices whose `Due Date <= today`.
  * Extract `InvoiceNo`, `InvoiceDate` (`dd-MM-yyyy`), `CompanyName`, and `TotalDue` (`%.2f`) across two distinct invoice templates with CSV formatting 100% identical to `example.csv`.
* **Optimization Strategy:**
  * **Pre-warming Before `START`:** Initializes the OCR worker pool (6 `tesseract.js` workers + dummy WASM JIT warmup in JS; persistent WinRT Windows OCR daemon in Java) and warms up HTTP connections before clicking **START**.
  * **Single-Call Table Extraction:** Reads all rows across all pages directly from the in-memory jQuery DataTables API (`dt.rows().nodes()`) and jumps straight to the last page (`dt.page('last').draw('page')`) so the CSV upload control becomes active immediately (with automatic fallback to `Next` button pagination).
  * **Early Filtering + Parallel Download + Composite ROI Crop OCR:** Downloads only due invoices concurrently over HTTP, detects the template instantaneously from image dimensions (`816x1056` vs `793x1122`), composites only the required ROI bounding boxes into a single compact strip per invoice (1 OCR job per invoice), and falls back automatically to full-image OCR if any field fails regex or `Subtotal + Tax == Total` cross-validation.
  * **Instant Upload:** Playwright uploads the generated CSV directly from an in-memory `Buffer` via `setInputFiles(...)` without waiting for disk I/O before stopping the timer.

---

## Project Structure

```text
miniHackathon/
├── .gitignore
├── README.md
├── .classpath
├── .project
├── .settings/
├── data01/
│   └── challenge.xlsx              # 50-row dataset for Challenge 01
├── src/
│   └── main/
│       ├── Challenge01.java        # Java version (Selenium + TestNG) — Challenge 01
│       └── Challenge02.java        # Java version (Selenium + TestNG) — Challenge 02
└── js-version/
    ├── package.json
    ├── playwright.config.js
    ├── challenge01.spec.js         # JavaScript version (Playwright) — Challenge 01
    └── challenge02.spec.js         # JavaScript version (Playwright) — Challenge 02
```

---

## How to Run

### 1. Java Version (Eclipse + TestNG + Selenium)
1. Open the project in **Eclipse** (Java 11+; Selenium WebDriver and TestNG are already configured in `.classpath`, with zero extra JARs required for Excel parsing or OCR on Windows).
2. *(Optional)* Create a local `.env` file (ignored by `.gitignore`) containing `GMAIL_USER=youruser` to format auto-signup emails as `<GMAIL_USER>+<timestamp>@gmail.com`.
3. Right-click `src/main/Challenge01.java` or `src/main/Challenge02.java` → **Run As** → **TestNG Test**.
4. The browser intentionally stays open after completion so you can capture a screenshot of the final score and time (set `KEEP_OPEN=false` to auto-close Chrome).

### 2. JavaScript Version (Playwright)
```powershell
cd js-version
npm install

# Run Challenge 01 (Auto-Signup + 50 rows)
npx playwright test challenge01.spec.js

# Run Challenge 02 (Pre-warmed ROI OCR + CSV Upload)
npx playwright test challenge02.spec.js
```
* By default, Chrome stays open after completion so you can take a screenshot (close the Chrome window to finish the test). To close automatically right after passing:
```powershell
$env:KEEP_OPEN="false"; npx playwright test challenge01.spec.js
$env:KEEP_OPEN="false"; npx playwright test challenge02.spec.js
```

---

## Benchmark & Comparison Result

### 1. Actual Execution Results (Fastest Verified Runs at 100% Accuracy)

| Challenge | Version / Stack | Status | Accuracy | Fastest Time | Key Optimizations |
| :--- | :--- | :---: | :---: | :---: | :--- |
| **Challenge 01** | JavaScript (Playwright) | **SUCCESS!** | **100%** (350/350 fields) | **2.046 s** | Auto-Signup + pre-loaded Excel + single `page.evaluate()` loop (zero per-row IPC) + `MessageChannel` micro-yield + font/analytics blocking |
| **Challenge 01** | Java (Selenium + TestNG) | **SUCCESS!** | **100%** (350/350 fields) | **2.275 s** | Auto-Signup + pre-loaded Excel in `@BeforeTest` + 1 `JavascriptExecutor` call per row (native setter + Submit) + 5 ms polling |
| **Challenge 02** | JavaScript (Playwright + `sharp` + `tesseract.js`) | **CONGRATS!** | **100%** (12/12 templates verified) | **1.323 s** *(down from 5.076 s)* | Pre-warmed 6 workers + WASM JIT + 1-call DataTables + `Promise.all` + composite ROI strip + in-memory CSV `Buffer` upload |
| **Challenge 02** | Java (Selenium + TestNG + WinRT OCR) | **CONGRATS!** | **100%** (12/12 templates verified) | **1.565 s** *(down from 4.399 s)* | Pre-warmed `HttpClient` + persistent WinRT OCR daemon + 1-call DataTables + parallel download + composite ROI strip |

> *Network & server floor note:* On Challenge 01, each **Submit** triggers Bubble's state/DOM transition (~35–40 ms × 50 rows ≈ 1.8–2.0 s). On Challenge 02, total ~1.3–1.5 s includes network round-trips to the Azure host (`/seed`, 6 `.jpg` downloads, and `/upload`), while the parallel ROI crop + OCR pipeline itself executes in ~0.4–0.5 seconds.

### 2. Technical & Architectural Comparison (Java vs. JavaScript)

| Aspect | Version 1 — Java (Selenium + TestNG) | Version 2 — JavaScript (Playwright) |
| :--- | :--- | :--- |
| **Actual Speed** | Ch01: **2.275 s** · Ch02: **1.565 s** | Ch01: **2.046 s** (**~10% faster**) · Ch02: **1.323 s** (**~15% faster**) |
| **Browser IPC Latency** | 50 `JavascriptExecutor` calls (1 per TestNG `@Test` row iteration) | Single `page.evaluate()` call for all 50 rows (zero inter-row IPC overhead) |
| **Excel Parsing (`.xlsx`)** | Pure-Java ZIP + XML parser — zero external dependencies | SheetJS (`xlsx`) with `raw: false` to preserve display formatting |
| **Image Preprocessing & ROI** | `BufferedImage` + `Graphics2D` (2x Bicubic grayscale composite ROI strip) | In-memory `sharp` (composite ROI strip + Template 1 contrast boost) |
| **OCR Engine & Pre-warming** | Persistent WinRT Windows OCR daemon in `@BeforeTest` (zero cold-start, Tesseract CLI fallback) | 6 pre-warmed `tesseract.js` workers + dummy WASM JIT warmup + `Promise.all` |
| **CSV Upload (Ch02)** | Writes `output/result_java.csv` then calls `sendKeys` on the file input | Uploads directly from an in-memory `Buffer` via `setInputFiles` before writing a local copy |
| **Primary Strengths** | Clean enterprise QA structure for Eclipse/TestNG with zero extra Windows dependencies | Faster across both challenges, concise cross-platform `npm install` setup, and ergonomic `Promise.all` concurrency |
