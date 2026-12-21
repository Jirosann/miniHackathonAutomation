# Automation Mini Hackathon — Java (Selenium + TestNG) & JavaScript (Playwright)

Solusi automasi end-to-end untuk dua tantangan RPA/Web Automation dengan prioritas **akurasi 100%** dan **waktu eksekusi secepat mungkin**, diimplementasikan dalam dua versi bahasa di dalam satu workspace:

1. **Versi 1 — Java:** Selenium WebDriver + TestNG (`@BeforeTest`, `@DataProvider`, `@Test`, `@AfterTest`)
2. **Versi 2 — JavaScript:** Playwright Test + SheetJS (`xlsx`) + `sharp` + `tesseract.js`

---

## Ringkasan Challenge

### Challenge 01 — Dynamic Form Automation
* **Target:** `https://www.theautomationchallenge.com/`
* **Dataset:** `data01/challenge.xlsx` (50 baris, 7 kolom = 350 field)
* **Tantangan Utama:**
  * Memerlukan sesi akun aktif sebelum timer **Start** berjalan.
  * Setiap kali tombol **Submit** ditekan, posisi, ukuran, atribut selector (`id`/`class`), dan posisi label dari ke-7 field (`Company Name`, `Address`, `EIN`, `Sector`, `Automation Tool`, `Annual Saving`, `Date`) berubah secara acak.
  * Pop-up simulasi reCAPTCHA muncul secara acak di tengah sesi.
* **Strategi Optimasi:**
  * **Auto-Signup Otomatis:** Mengisi modal Sign Up sebelum klik **Start** menggunakan nama `"Muhammad Nabil Al Qadri"`, email unik berbasis timestamp (`<GMAIL_USER>+<timestamp>@gmail.com` jika `GMAIL_USER` tersedia di `.env` lokal, atau fallback `nabil.auto.<timestamp>@gmail.com`), serta password acak — tanpa hardcode data pribadi.
  * **Pre-load Excel sebelum Timer Jalan:** Membaca seluruh 50 baris Excel ke memori sebelum tombol **Start** ditekan sambil mempertahankan format asli string (`$` dan `dd/MM/yyyy`).
  * **Eksekusi Ultra-Cepat & Akurat 100%:** Mengisi 7 input *visible* (tanpa memblokir CSS agar *decoy inputs* tetap tersembunyi) lewat native `HTMLInputElement.prototype.value` setter + dispatch event `input`, `change`, `blur`, menangani pop-up simulasi reCAPTCHA otomatis, dan menyinkronkan setiap perpindahan round secara ketat.

### Challenge 02 — Invoice Table & OCR Automation
* **Target:** `https://rpachallengeocr.azurewebsites.net/`
* **Tantangan Utama:**
  * Membaca seluruh baris tabel lintas halaman (*pagination* DataTables).
  * Memfilter hanya invoice dengan `Due Date <= hari ini`.
  * Mengekstrak `InvoiceNo`, `InvoiceDate` (`dd-MM-yyyy`), `CompanyName`, dan `TotalDue` (`%.2f`) dari dua variasi template invoice dengan format CSV 100% identik terhadap `example.csv`.
* **Strategi Optimasi:**
  * **Pre-warming Sebelum `START`:** Inisialisasi worker pool OCR (6 worker `tesseract.js` + dummy WASM JIT warmup di JS; persistent WinRT Windows OCR daemon di Java) dan koneksi HTTP keep-alive sebelum timer dimulai.
  * **Ekstraksi Tabel 1-Panggilan:** Membaca seluruh baris lintas halaman langsung dari memori jQuery DataTables (`dt.rows().nodes()`) sekaligus melompat ke halaman terakhir (`dt.page('last').draw('page')`) agar tombol upload langsung aktif, dengan fallback pagination `Next`.
  * **Filter Awal + Download Paralel + Composite ROI Crop OCR:** Hanya mengunduh invoice yang jatuh tempo secara paralel via HTTP, mendeteksi template instan dari dimensi gambar (`816x1056` vs `793x1122`), menggabungkan area ROI per invoice menjadi 1 strip kecil untuk OCR (1 job OCR per invoice), dengan **fallback otomatis ke full-image OCR** bila ada field yang gagal validasi regex/matematika (`Subtotal + Tax == Total`).
  * **Upload Instan:** Di Playwright, CSV di-upload langsung dari `Buffer` memori via `setInputFiles(...)` tanpa menunggu I/O disk terlebih dahulu.

---

## Struktur Proyek

```text
miniHackathon/
├── .gitignore
├── README.md
├── .classpath
├── .project
├── .settings/
├── data01/
│   └── challenge.xlsx              # Dataset 50 baris untuk Challenge 01
├── src/
│   └── main/
│       ├── Challenge01.java        # Versi Java (Selenium + TestNG) — Challenge 01
│       └── Challenge02.java        # Versi Java (Selenium + TestNG) — Challenge 02
└── js-version/
    ├── package.json
    ├── playwright.config.js
    ├── challenge01.spec.js         # Versi JavaScript (Playwright) — Challenge 01
    └── challenge02.spec.js         # Versi JavaScript (Playwright) — Challenge 02
```

---

## Cara Menjalankan

### 1. Versi Java (Eclipse + TestNG + Selenium)
1. Buka proyek di **Eclipse** (Java 11+, Selenium WebDriver & TestNG sudah terkonfigurasi di `.classpath`, tanpa perlu JAR tambahan untuk Excel maupun OCR di Windows).
2. *(Opsional)* Buat file `.env` lokal (diabaikan oleh `.gitignore`) berisi `GMAIL_USER=namauser` bila ingin email auto-signup Challenge 01 memakai format `<GMAIL_USER>+<timestamp>@gmail.com`.
3. Klik kanan `src/main/Challenge01.java` atau `src/main/Challenge02.java` → **Run As** → **TestNG Test**.
4. Browser dibiarkan terbuka setelah selesai agar skor dan waktu dapat di-screenshot (set `KEEP_OPEN=false` jika ingin browser langsung tertutup otomatis).

### 2. Versi JavaScript (Playwright)
```powershell
cd js-version
npm install

# Jalankan Challenge 01 (Auto-Signup + 50 baris)
npx playwright test challenge01.spec.js

# Jalankan Challenge 02 (Pre-warmed ROI OCR + Upload CSV)
npx playwright test challenge02.spec.js
```
* Browser otomatis tetap terbuka setelah challenge selesai untuk screenshot (tutup jendela Chrome untuk mengakhiri test). Untuk langsung menutup browser otomatis setelah lulus:
```powershell
$env:KEEP_OPEN="false"; npx playwright test challenge01.spec.js
$env:KEEP_OPEN="false"; npx playwright test challenge02.spec.js
```

---

## Benchmark & Comparison Result

### 1. Hasil Eksekusi Aktual (Tercepat dengan Akurasi 100%)

| Challenge | Versi / Stack | Status | Akurasi | Waktu Eksekusi Tercepat | Teknik Optimasi Utama |
| :--- | :--- | :---: | :---: | :---: | :--- |
| **Challenge 01** | JavaScript (Playwright) | **SUCCESS!** | **100%** (350/350 fields) | **2.046 s** | Auto-Signup + pre-load Excel + 1 `page.evaluate()` penuh (nol IPC per baris) + `MessageChannel` micro-yield + blokir font/analytics |
| **Challenge 01** | Java (Selenium + TestNG) | **SUCCESS!** | **100%** (350/350 fields) | **2.275 s** | Auto-Signup + pre-load Excel di `@BeforeTest` + 1 `JavascriptExecutor` per baris (native setter + Submit) + polling 5 ms |
| **Challenge 02** | JavaScript (Playwright + `sharp` + `tesseract.js`) | **CONGRATS!** | **100%** (12/12 template verified) | **1.323 s** *(turun dari 5.076 s)* | Pre-warm 6 worker + WASM JIT + 1-call DataTables + `Promise.all` + composite ROI strip + upload CSV dari memori |
| **Challenge 02** | Java (Selenium + TestNG + WinRT OCR) | **CONGRATS!** | **100%** (12/12 template verified) | **1.565 s** *(turun dari 4.399 s)* | Pre-warm `HttpClient` + persistent WinRT OCR daemon + 1-call DataTables + download paralel + composite ROI strip |

> *Catatan bottleneck jaringan & server:* Pada Challenge 01, setiap klik **Submit** memicu pembaruan state/DOM dari mesin Bubble (~35–40 ms × 50 baris ≈ 1.8–2.0 s). Pada Challenge 02, total ~1.3–1.5 s sudah termasuk latensi jaringan round-trip ke server Azure (`/seed` + download 6 file `.jpg` + `/upload`), sedangkan proses ROI Crop + OCR paralel sendiri berjalan di kisaran ~0.4–0.5 detik.

### 2. Perbandingan Arsitektur & Teknis (Java vs JavaScript)

| Aspek | Versi 1 — Java (Selenium + TestNG) | Versi 2 — JavaScript (Playwright) |
| :--- | :--- | :--- |
| **Kecepatan Aktual** | Ch01: **2.275 s** · Ch02: **1.565 s** | Ch01: **2.046 s** (**~10% lebih cepat**) · Ch02: **1.323 s** (**~15% lebih cepat**) |
| **Latensi IPC Browser** | 50 panggilan `JavascriptExecutor` terpisah (1 per iterasi `@Test` TestNG) | 1 panggilan `page.evaluate()` tunggal untuk seluruh 50 baris (nol overhead IPC antar baris) |
| **Penanganan Excel (`.xlsx`)** | Pure-Java ZIP + XML parser — tanpa dependensi eksternal tambahan | SheetJS (`xlsx`) dengan opsi `raw: false` |
| **Image Preprocessing & ROI** | `BufferedImage` + `Graphics2D` (composite ROI strip 2x Bicubic grayscale) | `sharp` in-memory (composite ROI strip + contrast boost Template 1) |
| **Mesin OCR & Pre-warming** | Persistent WinRT Windows OCR daemon di `@BeforeTest` (zero cold-start, fallback Tesseract CLI) | 6 pre-warmed `tesseract.js` workers + dummy WASM JIT warmup + paralel `Promise.all` |
| **Upload CSV (Ch02)** | Menulis `output/result_java.csv` lalu `sendKeys` ke input file | Upload langsung dari `Buffer` memori via `setInputFiles` sebelum menulis salinan lokal |
| **Kelebihan Masing-masing** | Terstruktur rapi untuk ekosistem QA enterprise berbasis Eclipse/TestNG tanpa library tambahan di Windows | Lebih cepat di kedua challenge, linting/setup lintas OS ringkas (`npm install`), dan paralelisasi `Promise.all` sangat bersih |
