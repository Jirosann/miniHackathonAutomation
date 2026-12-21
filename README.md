# Automation Mini Hackathon — Java (Selenium + TestNG) & JavaScript (Playwright)

Solusi automasi end-to-end untuk dua tantangan RPA/Web Automation dengan target **akurasi 100%** dan **waktu eksekusi secepat mungkin**, diimplementasikan dalam dua versi bahasa di dalam satu workspace:

1. **Versi 1 — Java:** Selenium WebDriver + TestNG (`@BeforeTest`, `@DataProvider`, `@Test`, `@AfterTest`)
2. **Versi 2 — JavaScript:** Playwright Test + SheetJS (`xlsx`) + `sharp` + `tesseract.js`

---

## Ringkasan Challenge

### Challenge 01 — Dynamic Form Automation
* **Target:** `https://www.theautomationchallenge.com/`
* **Dataset:** `data01/challenge.xlsx` (50 baris, 7 kolom)
* **Tantangan Utama:**
  * Setiap kali tombol **Submit** ditekan, posisi, ukuran, atribut selector (`id`/`class`), dan posisi label dari ke-7 field (`Company Name`, `Address`, `EIN`, `Sector`, `Automation Tool`, `Annual Saving`, `Date`) berubah secara acak.
  * Munculnya pop-up simulasi reCAPTCHA secara acak di tengah proses.
* **Strategi Implementasi:**
  * Membaca seluruh 50 baris Excel sambil menjaga format asli string (termasuk simbol `$` dan format tanggal `dd/MM/yyyy`) serta memetakan kolom berdasarkan nama header.
  * Dynamic DOM locator berbasis teks label yang sedang *visible* (`displayed`) yang dipasangkan dengan elemen `<input>` aktif di container terdekat (tanpa locator statis).
  * Helper otomatis untuk mendeteksi, mengklik, dan menunggu penutupan pop-up simulasi reCAPTCHA.
  * Sinkronisasi cepat berbasis status tombol progress `Round N of 50` tanpa jeda statis berlebihan, serta menahan jendela browser tetap terbuka di akhir untuk screenshot hasil.

### Challenge 02 — Invoice Table & OCR Automation
* **Target:** `https://rpachallengeocr.azurewebsites.net/`
* **Tantangan Utama:**
  * Membaca seluruh baris tabel lintas halaman (*pagination* DataTables `Next`).
  * Memfilter hanya invoice dengan `Due Date <= hari ini`.
  * Mengekstrak `InvoiceNo`, `InvoiceDate` (`dd-MM-yyyy`), `CompanyName`, dan `TotalDue` (`%.2f`) dari dua variasi template invoice dengan format CSV 100% identik terhadap `example.csv`.
* **Strategi Implementasi:**
  * **Java:** Download paralel via `java.net.http.HttpClient` + `ExecutorService`, image preprocessing 2x Bicubic grayscale, batch OCR (Windows Built-in OCR dengan fallback Tesseract CLI), serta validasi silang `Subtotal + Tax == Total`.
  * **JavaScript (Playwright):** Pre-warming worker pool `tesseract.js` sebelum klik **START**, paralelisasi penuh dengan `Promise.all` (HTTP `fetch` + preprocessing `sharp` 2x grayscale + crop header kanan-atas 3x untuk Template 1 + OCR paralel) sambil mempertahankan urutan baris tabel asli.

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
2. Klik kanan `src/main/Challenge01.java` atau `src/main/Challenge02.java` → **Run As** → **TestNG Test**.
3. *(Khusus Challenge 01)* Jika website meminta login sebelum **Start**, login pada jendela Chrome yang terbuka (skrip akan menunggu lalu otomatis melanjutkan) atau set environment variable `CH01_EMAIL` dan `CH01_PASSWORD` untuk login otomatis.
4. Hasil CSV Challenge 02 disimpan di `output/result_java.csv`, dan browser tetap terbuka setelah selesai agar skor dapat di-screenshot.

### 2. Versi JavaScript (Playwright)
```powershell
cd js-version
npm install

# Jalankan Challenge 01
npx playwright test challenge01.spec.js

# Jalankan Challenge 02
npx playwright test challenge02.spec.js
```
* Hasil CSV Challenge 02 disimpan di `output/result_js.csv`.
* Secara default browser tetap terbuka setelah challenge selesai untuk screenshot (tutup jendela Chrome untuk mengakhiri test). Untuk langsung menutup browser secara otomatis setelah test lulus, jalankan dengan `KEEP_OPEN=false`:
```powershell
$env:KEEP_OPEN="false"; npx playwright test challenge02.spec.js
```

---

## Benchmark & Comparison Result

### 1. Hasil Eksekusi Aktual

| Challenge | Versi / Stack | Status | Akurasi | Waktu Eksekusi | Catatan |
| :--- | :--- | :---: | :---: | :---: | :--- |
| **Challenge 01** | Java (Selenium + TestNG) | `[TBD]` | `[TBD]` | `[TBD]` | Memerlukan sesi login akun pada `theautomationchallenge.com` |
| **Challenge 01** | JavaScript (Playwright) | `[TBD]` | `[TBD]` | `[TBD]` | Memerlukan sesi login akun pada `theautomationchallenge.com` |
| **Challenge 02** | Java (Selenium + TestNG + Windows OCR) | **CONGRATS!** | **100%** (12/12 template verified) | **4.399 s** | Download paralel `HttpClient` + batch Windows OCR |
| **Challenge 02** | JavaScript (Playwright + `sharp` + `tesseract.js`) | **CONGRATS!** | **100%** (12/12 template verified) | **5.076 s** | Pre-warmed 4 workers + paralel `Promise.all` |

> *Kolom `[TBD]` pada Challenge 01 dapat dilengkapi langsung setelah menjalankan skrip dengan akun aktif dan mengambil screenshot skor serta waktu terbaik.*

### 2. Perbandingan Arsitektur & Teknis (Java vs JavaScript)

| Aspek | Versi 1 — Java (Selenium + TestNG) | Versi 2 — JavaScript (Playwright) |
| :--- | :--- | :--- |
| **Browser Automation & Waiting** | Selenium WebDriver 4 + `WebDriverWait` eksplisit dengan polling cepat (25 ms) | Playwright Test dengan auto-waiting bawaan, filter `:visible`, dan `locator.fill()` cepat |
| **Struktur Test & Data-Driven** | Anotasi TestNG (`@BeforeTest`, `@DataProvider`, `@Test`, `@AfterTest`) untuk eksekusi 50 baris terstruktur | `async/await` loop tunggal dalam `test()` dengan kontrol langsung atas lifecycle halaman |
| **Dynamic DOM Strategy (Ch01)** | 1 panggilan `JavascriptExecutor` per baris untuk memetakan 7 label *visible* ke `<input>` terdekat + tombol `Submit` | Penandaan dinamis berbasis label `:visible` di DOM diikuti `locator.fill()` native agar event form tetap terpicu |
| **Penanganan Excel (`.xlsx`)** | Pure-Java ZIP + XML parser (`xl/sharedStrings.xml` & `sheet1.xml`) — nol dependensi eksternal tambahan | SheetJS (`xlsx`) dengan opsi `raw: false` untuk mempertahankan format teks, mata uang, dan tanggal |
| **Image Preprocessing (Ch02)** | `BufferedImage` + `Graphics2D` (2x Bicubic upscaling + grayscale) | `sharp` in-memory (2x Bicubic upscaling + grayscale, plus crop header kanan-atas 3x untuk Template 1) |
| **Mesin OCR & Paralelisasi (Ch02)** | `ExecutorService` + `HttpClient` paralel, diikuti 1 pemanggilan batch Windows Built-in OCR (fallback Tesseract CLI) | Pre-warmed `tesseract.js` Scheduler (4 worker) sebelum **START** + `Promise.all` penuh sambil menjaga urutan baris tabel |
| **Keunggulan Utama** | Waktu eksekusi Challenge 02 tercepat (**4.399 s**) dengan nol dependensi eksternal di luar Selenium & TestNG | Setup ringkas lintas platform (Windows/macOS/Linux) via `npm install`, `async/await` modern, dan `Promise.all` bersih |
