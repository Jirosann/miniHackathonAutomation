package main;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;

import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.testng.Assert;
import org.testng.annotations.AfterTest;
import org.testng.annotations.BeforeTest;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * Challenge 02: RPA Challenge OCR (https://rpachallengeocr.azurewebsites.net/)
 *
 * Fitur utama:
 * - Mengklik tombol START dan menunggu tabel real + hash selesai di-seed via AJAX.
 * - Membaca seluruh baris di seluruh halaman pagination (DataTables Next).
 * - Memfilter hanya invoice dengan Due Date <= hari ini (LocalDate.now()).
 * - Mengunduh file invoice secara paralel via Java HttpClient dan melakukan image preprocessing
 *   (2x Bicubic upscaling ke PNG) agar akurasi OCR 100%.
 * - Menjalankan batch OCR menggunakan Windows Built-in OCR (Windows.Media.Ocr) tanpa butuh
 *   dependency eksternal (dengan fallback otomatis ke Tesseract CLI jika tersedia).
 * - Menghasilkan CSV 100% identik dengan format example.csv lalu meng-upload untuk menghentikan timer.
 */
public class Challenge02 {

	private static final String TARGET_URL = "https://rpachallengeocr.azurewebsites.net/";
	private static final String OUTPUT_DIR = "C:\\Users\\ASUS\\eclipse-workspace\\miniHackathon\\output";
	private static final String OUTPUT_CSV_PATH = OUTPUT_DIR + "\\result_java.csv";

	private static final DateTimeFormatter TABLE_AND_CSV_DATE_FMT = DateTimeFormatter.ofPattern("dd-MM-yyyy");
	private static final DateTimeFormatter ISO_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
	private static final DateTimeFormatter TEXT_MONTH_DATE_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH);

	private static final Pattern PATTERN_ISO_DATE = Pattern.compile("\\b(\\d{4}-\\d{2}-\\d{2})\\b");
	private static final Pattern PATTERN_TEXT_DATE = Pattern.compile("\\b([A-Z][a-z]{2}\\s+\\d{1,2},\\s*\\d{4})\\b");
	private static final Pattern PATTERN_INVOICE_NO_T2 = Pattern.compile("Invoice\\s*#\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
	private static final Pattern PATTERN_INVOICE_NO_T1 = Pattern.compile("#\\s*(\\d{3,})");
	private static final Pattern PATTERN_STREET_ADDRESS = Pattern.compile("^\\d{2,5}\\s+[A-Za-z].*");
	private static final Pattern PATTERN_AMOUNT_LINE = Pattern.compile("^[\\$€£\\s]*([\\d\\s,]+(?:\\.[\\dOo]{2})?)$");

	private WebDriver driver;
	private WebDriverWait wait;

	@BeforeTest
	public void beforeTest() {
		ChromeOptions options = new ChromeOptions();
		options.addArguments("--start-maximized");
		options.addArguments("--disable-notifications");

		driver = new ChromeDriver(options);
		wait = new WebDriverWait(driver, Duration.ofSeconds(20));

		driver.get(TARGET_URL);
		wait.until(ExpectedConditions.elementToBeClickable(By.id("start")));
	}

	@DataProvider(name = "ocrConfig")
	public Object[][] dp() {
		return new Object[][] {
			new Object[] { TARGET_URL, OUTPUT_CSV_PATH }
		};
	}

	@Test(dataProvider = "ocrConfig")
	public void solveOcrChallenge(String baseUrl, String outputCsvPath) throws Exception {
		// 1. Klik tombol START untuk memulai timer dan seed data challenge sesungguhnya
		WebElement startBtn = wait.until(ExpectedConditions.elementToBeClickable(By.id("start")));
		startBtn.click();

		// Tunggu AJAX /seed selesai: input#hash terisi dan baris tabel tersedia
		wait.until(d -> {
			String hashVal = d.findElement(By.id("hash")).getAttribute("value");
			List<WebElement> rows = d.findElements(By.cssSelector("#tableSandbox tbody tr"));
			return hashVal != null && !hashVal.trim().isEmpty() && !rows.isEmpty();
		});

		// 2. Baca seluruh halaman pagination & filter Due Date <= hari ini
		LocalDate today = LocalDate.now();
		List<InvoiceRow> dueRows = collectDueInvoiceRows(today);
		System.out.println("[Challenge02] Total invoice dengan Due Date <= " + today.format(TABLE_AND_CSV_DATE_FMT)
				+ ": " + dueRows.size());
		Assert.assertFalse(dueRows.isEmpty(), "Tidak ditemukan invoice yang jatuh tempo (Due Date <= hari ini).");

		// 3. Download paralel + 2x Bicubic upscaling (image preprocessing untuk akurasi OCR 100%)
		Path tmpDir = Paths.get(OUTPUT_DIR, "tmp_invoices");
		Files.createDirectories(tmpDir);
		List<Path> preprocessedPaths = downloadAndPreprocessInvoices(dueRows, tmpDir);

		// 4. Jalankan batch OCR pada semua gambar invoice sekaligus
		Map<Path, List<String>> ocrResults = runBatchOcr(preprocessedPaths);

		// 5. Parse 4 field (InvoiceNo, InvoiceDate, CompanyName, TotalDue) & tulis ke CSV
		List<String> csvLines = new ArrayList<>();
		csvLines.add("ID,DueDate,InvoiceNo,InvoiceDate,CompanyName,TotalDue");

		for (int i = 0; i < dueRows.size(); i++) {
			InvoiceRow row = dueRows.get(i);
			List<String> lines = ocrResults.getOrDefault(preprocessedPaths.get(i), Collections.emptyList());
			ParsedInvoice parsed = parseInvoiceText(lines, row.invoiceUrl);

			String csvRow = String.join(",",
					row.id,
					row.dueDateText,
					parsed.invoiceNo,
					parsed.invoiceDate,
					parsed.companyName,
					parsed.totalDue);
			csvLines.add(csvRow);
			System.out.println("[Challenge02] Row " + (i + 1) + ": " + csvRow);
		}

		File csvFile = writeCsvFile(outputCsvPath, csvLines);
		System.out.println("[Challenge02] CSV berhasil dibuat: " + csvFile.getAbsolutePath());

		// 6. Upload file CSV (saat ini sudah berada di halaman terakhir sehingga #submit terlihat)
		wait.until(ExpectedConditions.visibilityOfElementLocated(By.id("submit")));
		WebElement fileInput = driver.findElement(By.cssSelector("#submit input[type='file']"));
		fileInput.sendKeys(csvFile.getAbsolutePath());

		// 7. Tunggu hasil penilaian tampil dan verifikasi lulus (CONGRATS!)
		wait.until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".success-container")));
		String badge = driver.findElement(By.cssSelector(".success-badge")).getText().trim();
		String score = driver.findElement(By.cssSelector(".success-score")).getText().trim();
		System.out.println("======================================================================");
		System.out.println("[Challenge02] STATUS : " + badge);
		System.out.println("[Challenge02] HASIL  : " + score);
		System.out.println("======================================================================");

		Assert.assertEquals(badge.toUpperCase(Locale.ROOT), "CONGRATS!", "Challenge 02 belum lulus: " + score);
	}

	@AfterTest
	public void afterTest() {
		System.out.println("[Challenge02] Browser sengaja dibiarkan terbuka agar skor dan waktu dapat di-screenshot.");
		// Tidak memanggil driver.quit() sesuai spesifikasi agar hasil dapat di-screenshot
	}

	// =========================================================================
	// Scraping Tabel + Pagination + Filter Tanggal
	// =========================================================================

	private List<InvoiceRow> collectDueInvoiceRows(LocalDate today) {
		List<InvoiceRow> dueRows = new ArrayList<>();

		while (true) {
			List<WebElement> trs = driver.findElements(By.cssSelector("#tableSandbox tbody tr"));
			for (WebElement tr : trs) {
				List<WebElement> tds = tr.findElements(By.tagName("td"));
				if (tds.size() < 4) {
					continue;
				}
				String id = tds.get(1).getText().trim();
				String dueDateText = tds.get(2).getText().trim();
				String invoiceUrl = tds.get(3).findElement(By.tagName("a")).getAttribute("href");

				LocalDate dueDate = LocalDate.parse(dueDateText, TABLE_AND_CSV_DATE_FMT);
				if (!dueDate.isAfter(today)) {
					dueRows.add(new InvoiceRow(id, dueDateText, invoiceUrl));
				}
			}

			// Cek tombol Next DataTables; jika sudah disabled berarti sudah di halaman terakhir
			WebElement nextBtn = driver.findElement(By.id("tableSandbox_next"));
			String nextClass = nextBtn.getAttribute("class");
			if (nextClass != null && nextClass.contains("disabled")) {
				break;
			}
			nextBtn.click();
		}

		return dueRows;
	}

	// =========================================================================
	// Download Paralel + Image Preprocessing (2x Bicubic Upscaling)
	// =========================================================================

	private List<Path> downloadAndPreprocessInvoices(List<InvoiceRow> rows, Path tmpDir) throws Exception {
		HttpClient http = HttpClient.newBuilder()
				.connectTimeout(Duration.ofSeconds(15))
				.followRedirects(HttpClient.Redirect.NORMAL)
				.build();

		int poolSize = Math.min(Math.max(rows.size(), 1), 6);
		ExecutorService pool = Executors.newFixedThreadPool(poolSize);
		List<Future<Path>> futures = new ArrayList<>();

		try {
			for (int i = 0; i < rows.size(); i++) {
				final int idx = i;
				final InvoiceRow row = rows.get(i);
				futures.add(pool.submit(new Callable<Path>() {
					@Override
					public Path call() throws Exception {
						HttpRequest req = HttpRequest.newBuilder()
								.uri(URI.create(row.invoiceUrl))
								.timeout(Duration.ofSeconds(15))
								.GET()
								.build();
						HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
						if (resp.statusCode() != 200) {
							throw new IllegalStateException("Gagal download invoice (" + resp.statusCode() + "): " + row.invoiceUrl);
						}

						BufferedImage src = ImageIO.read(new ByteArrayInputStream(resp.body()));
						if (src == null) {
							throw new IllegalStateException("Gagal decode gambar invoice: " + row.invoiceUrl);
						}

						// Upscale 2x Bicubic agar tanda titik desimal (.) dan angka terbaca 100% presisi
						int newW = src.getWidth() * 2;
						int newH = src.getHeight() * 2;
						BufferedImage scaled = new BufferedImage(newW, newH, BufferedImage.TYPE_BYTE_GRAY);
						Graphics2D g2d = scaled.createGraphics();
						try {
							g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
							g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
							g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
							g2d.drawImage(src, 0, 0, newW, newH, null);
						} finally {
							g2d.dispose();
						}

						Path outPng = tmpDir.resolve("invoice_" + idx + ".png");
						ImageIO.write(scaled, "png", outPng.toFile());
						return outPng;
					}
				}));
			}

			List<Path> results = new ArrayList<>(rows.size());
			for (Future<Path> f : futures) {
				results.add(f.get());
			}
			return results;
		} finally {
			pool.shutdownNow();
		}
	}

	// =========================================================================
	// Batch OCR: Windows Built-in OCR (Primary) + Tesseract CLI (Fallback)
	// =========================================================================

	private Map<Path, List<String>> runBatchOcr(List<Path> imagePaths) throws Exception {
		try {
			Map<Path, List<String>> winOcr = runWindowsBuiltInBatchOcr(imagePaths);
			if (!winOcr.isEmpty()) {
				return winOcr;
			}
		} catch (Exception e) {
			System.out.println("[Challenge02] Windows OCR tidak tersedia (" + e.getMessage() + "), mencoba Tesseract CLI...");
		}
		return runTesseractFallbackOcr(imagePaths);
	}

	private Map<Path, List<String>> runWindowsBuiltInBatchOcr(List<Path> imagePaths) throws Exception {
		Path scriptFile = Paths.get(OUTPUT_DIR, "tmp_invoices", "run_win_ocr.ps1");
		String psScript =
			"param([Parameter(ValueFromRemainingArguments=$true)][string[]]$ImagePaths)\n" +
			"$OutputEncoding = [System.Text.Encoding]::UTF8\n" +
			"[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n" +
			"Add-Type -AssemblyName System.Runtime.WindowsRuntime\n" +
			"$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { " +
			"  $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' " +
			"})[0]\n" +
			"Function Await($WinRtTask, $ResultType) {\n" +
			"  $asTask = $asTaskGeneric.MakeGenericMethod($ResultType)\n" +
			"  $netTask = $asTask.Invoke($null, @($WinRtTask))\n" +
			"  $netTask.Wait(-1) | Out-Null\n" +
			"  return $netTask.Result\n" +
			"}\n" +
			"[Windows.Storage.StorageFile,Windows.Storage,ContentType=WindowsRuntime] | Out-Null\n" +
			"[Windows.Media.Ocr.OcrEngine,Windows.Foundation,ContentType=WindowsRuntime] | Out-Null\n" +
			"[Windows.Foundation.IAsyncOperation`1,Windows.Foundation,ContentType=WindowsRuntime] | Out-Null\n" +
			"[Windows.Graphics.Imaging.BitmapDecoder,Windows.Foundation,ContentType=WindowsRuntime] | Out-Null\n" +
			"$ocr = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages()\n" +
			"if ($null -eq $ocr) { throw 'Windows OcrEngine unavailable' }\n" +
			"for ($i = 0; $i -lt $ImagePaths.Count; $i++) {\n" +
			"  $p = $ImagePaths[$i]\n" +
			"  Write-Output \"<<<FILE_INDEX:$i>>>\"\n" +
			"  $sf = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($p)) ([Windows.Storage.StorageFile])\n" +
			"  $stream = Await ($sf.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])\n" +
			"  try {\n" +
			"    $dec = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])\n" +
			"    $bmp = Await ($dec.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])\n" +
			"    $res = Await ($ocr.RecognizeAsync($bmp)) ([Windows.Media.Ocr.OcrResult])\n" +
			"    foreach ($line in $res.Lines) { Write-Output $line.Text }\n" +
			"  } finally { $stream.Dispose() }\n" +
			"}\n";

		Files.write(scriptFile, psScript.getBytes(StandardCharsets.UTF_8));

		List<String> cmd = new ArrayList<>();
		cmd.add("powershell.exe");
		cmd.add("-NoProfile");
		cmd.add("-ExecutionPolicy");
		cmd.add("Bypass");
		cmd.add("-File");
		cmd.add(scriptFile.toAbsolutePath().toString());
		for (Path p : imagePaths) {
			cmd.add(p.toAbsolutePath().toString());
		}

		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.redirectErrorStream(true);
		Process proc = pb.start();

		Map<Path, List<String>> results = new HashMap<>();
		List<String> currentLines = null;
		StringBuilder allOut = new StringBuilder();

		try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = br.readLine()) != null) {
				allOut.append(line).append('\n');
				if (line.startsWith("<<<FILE_INDEX:") && line.endsWith(">>>")) {
					int idx = Integer.parseInt(line.substring(14, line.length() - 3).trim());
					currentLines = new ArrayList<>();
					results.put(imagePaths.get(idx), currentLines);
				} else if (currentLines != null && !line.trim().isEmpty()) {
					currentLines.add(line.trim());
				}
			}
		}

		int exitCode = proc.waitFor();
		if (exitCode != 0) {
			throw new IllegalStateException("Windows OCR gagal (exit " + exitCode + "): " + allOut);
		}
		return results;
	}

	private Map<Path, List<String>> runTesseractFallbackOcr(List<Path> imagePaths) throws Exception {
		Map<Path, List<String>> results = new HashMap<>();
		String tesseractExe = new File("C:\\Program Files\\Tesseract-OCR\\tesseract.exe").exists()
				? "C:\\Program Files\\Tesseract-OCR\\tesseract.exe"
				: "tesseract";

		for (Path img : imagePaths) {
			ProcessBuilder pb = new ProcessBuilder(
					tesseractExe, img.toAbsolutePath().toString(), "stdout", "--psm", "6");
			pb.redirectErrorStream(true);
			Process proc = pb.start();
			List<String> lines = new ArrayList<>();
			try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
				String line;
				while ((line = br.readLine()) != null) {
					if (!line.trim().isEmpty()) {
						lines.add(line.trim());
					}
				}
			}
			int exit = proc.waitFor();
			if (exit != 0) {
				throw new IllegalStateException("Tesseract CLI tidak ditemukan / gagal (exit " + exit + ").");
			}
			results.put(img, lines);
		}
		return results;
	}

	// =========================================================================
	// Ekstraksi & Normalisasi 4 Field dari Teks OCR (Template 1 & Template 2)
	// =========================================================================

	private ParsedInvoice parseInvoiceText(List<String> lines, String sourceUrl) {
		String fullText = String.join("\n", lines);

		// 1. CompanyName: baris tepat di atas baris alamat jalan pertama (berlaku untuk Template 1 & 2,
		//    sekaligus otomatis melewati teks logo bergaya di baris pertama Template 1).
		String companyName = extractCompanyName(lines);

		// 2. InvoiceNo: Template 2 ("Invoice #284228") atau Template 1 ("# 11577")
		String invoiceNo = "";
		Matcher m2 = PATTERN_INVOICE_NO_T2.matcher(fullText);
		if (m2.find()) {
			invoiceNo = m2.group(1);
		} else {
			Matcher m1 = PATTERN_INVOICE_NO_T1.matcher(fullText);
			if (m1.find()) {
				invoiceNo = m1.group(1);
			}
		}

		// 3. InvoiceDate: konversi ke format dd-MM-yyyy sesuai example.csv
		String invoiceDate = "";
		Matcher mdIso = PATTERN_ISO_DATE.matcher(fullText);
		if (mdIso.find()) {
			LocalDate dt = LocalDate.parse(mdIso.group(1), ISO_DATE_FMT);
			invoiceDate = dt.format(TABLE_AND_CSV_DATE_FMT);
		} else {
			Matcher mdTxt = PATTERN_TEXT_DATE.matcher(fullText);
			if (mdTxt.find()) {
				String normalized = mdTxt.group(1).replaceAll("\\s+", " ");
				LocalDate dt = LocalDate.parse(normalized, TEXT_MONTH_DATE_FMT);
				invoiceDate = dt.format(TABLE_AND_CSV_DATE_FMT);
			}
		}

		// 4. TotalDue: ambil nominal akhir & verifikasi Subtotal + Tax == Total
		String totalDue = extractTotalDue(lines, fullText);

		if (companyName.isEmpty() || invoiceNo.isEmpty() || invoiceDate.isEmpty() || totalDue.isEmpty()) {
			throw new IllegalStateException("Ekstraksi OCR tidak lengkap untuk " + sourceUrl
					+ " -> company=" + companyName + ", no=" + invoiceNo
					+ ", date=" + invoiceDate + ", total=" + totalDue
					+ "\nRaw OCR:\n" + fullText);
		}

		return new ParsedInvoice(invoiceNo, invoiceDate, companyName, totalDue);
	}

	private String extractCompanyName(List<String> lines) {
		// Baris tepat sebelum alamat jalan pertama (sebelum bagian "Bill To:" / "Att:")
		for (int i = 1; i < lines.size(); i++) {
			String curr = lines.get(i);
			if (curr.toLowerCase(Locale.ROOT).startsWith("bill to")
					|| curr.toLowerCase(Locale.ROOT).startsWith("att:")) {
				break;
			}
			if (PATTERN_STREET_ADDRESS.matcher(curr).matches()) {
				String candidate = lines.get(i - 1).trim();
				if (!candidate.isEmpty() && !candidate.equalsIgnoreCase("INVOICE")) {
					return candidate;
				}
			}
		}
		// Fallback jika format alamat berbeda
		for (String line : lines) {
			if (!line.equalsIgnoreCase("INVOICE") && !line.startsWith("#") && line.length() > 2) {
				return line.trim();
			}
		}
		return "";
	}

	private String extractTotalDue(List<String> lines, String fullText) {
		// Kumpulkan seluruh angka nominal uang dari baris-baris OCR secara berurutan
		List<Double> amounts = new ArrayList<>();
		for (String line : lines) {
			String trimmed = line.trim();
			// Abaikan nomor invoice / PO / telepon / tanggal / kuantitas bulat kecil tanpa simbol & desimal
			if (trimmed.contains("#") || trimmed.toLowerCase(Locale.ROOT).startsWith("po ")
					|| trimmed.contains("-") || trimmed.contains("(")) {
				continue;
			}
			// Hanya terima baris yang memiliki tanda desimal (.xx) atau simbol mata uang ($ / €)
			boolean hasCurrency = trimmed.contains("$") || trimmed.contains("€") || trimmed.contains("£");
			boolean hasDecimal = trimmed.matches(".*\\.[\\dOo]{2}$");
			if (!hasCurrency && !hasDecimal) {
				continue;
			}
			Matcher m = PATTERN_AMOUNT_LINE.matcher(trimmed);
			if (m.matches()) {
				Double val = parseCurrencyAmount(m.group(1));
				if (val != null && val > 0) {
					amounts.add(val);
				}
			}
		}

		if (amounts.isEmpty()) {
			return "";
		}

		// Validasi silang akurasi 100%: pada kedua template, 3 nominal terakhir di tabel adalah
		// [Subtotal, Tax (20%), Total] sehingga Subtotal + Tax == Total.
		if (amounts.size() >= 3) {
			double total = amounts.get(amounts.size() - 1);
			double tax = amounts.get(amounts.size() - 2);
			double subtotal = amounts.get(amounts.size() - 3);
			if (Math.abs((subtotal + tax) - total) <= 0.02) {
				return String.format(Locale.US, "%.2f", total);
			}
			// Jika titik desimal pada Total hilang (mis. 413960 vs 3449.67 + 689.93 = 4139.60)
			if (Math.abs((subtotal + tax) - (total / 100.0)) <= 0.02) {
				return String.format(Locale.US, "%.2f", total / 100.0);
			}
		}

		// Fallback: nominal terakhir pada invoice adalah Total
		double last = amounts.get(amounts.size() - 1);
		return String.format(Locale.US, "%.2f", last);
	}

	private Double parseCurrencyAmount(String raw) {
		if (raw == null) {
			return null;
		}
		// Bersihkan spasi & pemisah ribuan koma, koreksi OCR O/o pada digit desimal
		String cleaned = raw.replaceAll("[\\s,]", "")
				.replaceAll("(?<=\\.)([\\dOo]{2})$", "$1")
				.replace('O', '0')
				.replace('o', '0');
		try {
			return Double.parseDouble(cleaned);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private File writeCsvFile(String outputPath, List<String> lines) throws Exception {
		File file = new File(outputPath);
		File parent = file.getParentFile();
		if (parent != null && !parent.exists()) {
			parent.mkdirs();
		}
		try (BufferedWriter bw = new BufferedWriter(
				new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8))) {
			for (int i = 0; i < lines.size(); i++) {
				bw.write(lines.get(i));
				if (i < lines.size() - 1) {
					bw.write("\n");
				}
			}
		}
		return file;
	}

	// =========================================================================
	// Data Models (Java 11 compatible)
	// =========================================================================

	private static final class InvoiceRow {
		final String id;
		final String dueDateText;
		final String invoiceUrl;

		InvoiceRow(String id, String dueDateText, String invoiceUrl) {
			this.id = id;
			this.dueDateText = dueDateText;
			this.invoiceUrl = invoiceUrl;
		}
	}

	private static final class ParsedInvoice {
		final String invoiceNo;
		final String invoiceDate;
		final String companyName;
		final String totalDue;

		ParsedInvoice(String invoiceNo, String invoiceDate, String companyName, String totalDue) {
			this.invoiceNo = invoiceNo;
			this.invoiceDate = invoiceDate;
			this.companyName = companyName;
			this.totalDue = totalDue;
		}
	}
}
