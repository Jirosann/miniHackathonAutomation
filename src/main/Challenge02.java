package main;

import java.awt.Color;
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
import org.openqa.selenium.JavascriptExecutor;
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
 * Optimasi Kecepatan Maksimal & Akurasi 100%:
 * - Pre-warm HttpClient (DNS + TLS) & persistent WinRT Windows OCR daemon di @BeforeTest
 *   SEBELUM tombol START diklik (menghilangkan cold-start ~2.5 detik dari hitungan timer!).
 * - Ekstraksi seluruh baris lintas halaman (1..N) dalam 1 panggilan JS via API DataTables
 *   sekaligus lompat ke halaman terakhir agar #submit langsung visible.
 * - Filter awal Due Date <= LocalDate.now() sehingga hanya invoice jatuh tempo yang diunduh & di-OCR.
 * - Download paralel via HttpClient + ROI Crop spesifik per template (Template 1: 816x1056,
 *   Template 2: 793x1122) + validasi silang Subtotal + Tax == Total, dengan fallback otomatis
 *   ke full-image OCR agar akurasi terjaga 100%.
 */
public class Challenge02 {

	private static final String TARGET_URL = "https://rpachallengeocr.azurewebsites.net/";
	private static final String OUTPUT_DIR = "C:\\Users\\ASUS\\eclipse-workspace\\miniHackathon\\output";
	private static final String OUTPUT_CSV_PATH = OUTPUT_DIR + "\\result_java.csv";

	private static final DateTimeFormatter TABLE_AND_CSV_DATE_FMT = DateTimeFormatter.ofPattern("dd-MM-yyyy");
	private static final DateTimeFormatter ISO_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
	private static final DateTimeFormatter TEXT_MONTH_DATE_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH);

	private static final Pattern PATTERN_ISO_DATE = Pattern.compile("\\b(\\d{4}-\\d{2}-\\d{2})\\b");
	private static final Pattern PATTERN_TEXT_DATE = Pattern.compile("\\b([A-Z][a-z]{2}\\s+\\d{1,2})[.,]\\s*(\\d{4})\\b");
	private static final Pattern PATTERN_INVOICE_NO_T2 = Pattern.compile("Invoice\\s*#\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
	private static final Pattern PATTERN_INVOICE_NO_T1 = Pattern.compile("#\\s*(\\d{3,})");
	private static final Pattern PATTERN_STREET_ADDRESS = Pattern.compile("^\\d{2,5}\\s+[A-Za-z].*");
	private static final Pattern PATTERN_DECIMAL_AMOUNT = Pattern.compile("[\\$€£]?\\s*([\\d][\\d\\s,.]*\\.[\\dOo]{2})\\b");

	private WebDriver driver;
	private JavascriptExecutor js;
	private WebDriverWait wait;
	private HttpClient httpClient;
	private Path tmpDir;
	private PersistentWinOcrDaemon ocrDaemon;

	@BeforeTest
	public void beforeTest() throws Exception {
		tmpDir = Paths.get(OUTPUT_DIR, "tmp_invoices");
		Files.createDirectories(tmpDir);

		httpClient = HttpClient.newBuilder()
				.connectTimeout(Duration.ofSeconds(15))
				.followRedirects(HttpClient.Redirect.NORMAL)
				.build();

		// Pre-warm paralel: mulai persistent WinRT OCR daemon + warm-up koneksi HTTP + buka Chrome
		ExecutorService initPool = Executors.newFixedThreadPool(2);
		Future<PersistentWinOcrDaemon> ocrFuture = initPool.submit(() -> {
			try {
				return new PersistentWinOcrDaemon(tmpDir);
			} catch (Exception e) {
				System.out.println("[Challenge02-Java] Persistent Windows OCR tidak tersedia (" + e.getMessage() + "), akan fallback ke Tesseract CLI.");
				return null;
			}
		});
		Future<?> httpWarmFuture = initPool.submit(() -> {
			try {
				HttpRequest warmReq = HttpRequest.newBuilder()
						.uri(URI.create(TARGET_URL + "invoices/example.csv"))
						.timeout(Duration.ofSeconds(10))
						.GET()
						.build();
				httpClient.send(warmReq, HttpResponse.BodyHandlers.discarding());
			} catch (Exception ignored) {
			}
		});

		ChromeOptions options = new ChromeOptions();
		options.addArguments("--start-maximized");
		options.addArguments("--disable-notifications");

		driver = new ChromeDriver(options);
		js = (JavascriptExecutor) driver;
		wait = new WebDriverWait(driver, Duration.ofSeconds(20), Duration.ofMillis(15));

		driver.get(TARGET_URL);
		wait.until(ExpectedConditions.elementToBeClickable(By.id("start")));

		// Pastikan pre-warm OCR daemon & HTTP selesai sebelum START diklik
		ocrDaemon = ocrFuture.get();
		httpWarmFuture.get();
		initPool.shutdownNow();
	}

	@DataProvider(name = "ocrConfig")
	public Object[][] dp() {
		return new Object[][] {
			new Object[] { TARGET_URL, OUTPUT_CSV_PATH }
		};
	}

	@Test(dataProvider = "ocrConfig")
	public void solveOcrChallenge(String baseUrl, String outputCsvPath) throws Exception {
		// 1. Klik START untuk memulai timer dan seed data challenge sesungguhnya
		WebElement startBtn = wait.until(ExpectedConditions.elementToBeClickable(By.id("start")));
		startBtn.click();

		// Tunggu AJAX /seed selesai: input#hash terisi & baris tabel siap
		wait.until(d -> Boolean.TRUE.equals(js.executeScript(
			"const h = document.getElementById('hash');" +
			"const rows = document.querySelectorAll('#tableSandbox tbody tr');" +
			"return !!(h && h.value && h.value.trim().length > 0 && rows.length > 0);"
		)));

		// 2. Ekstraksi instan seluruh halaman DataTables dalam 1 panggilan + filter awal Due Date <= hari ini
		LocalDate today = LocalDate.now();
		List<InvoiceRow> dueRows = collectDueInvoiceRowsInstant(today);
		System.out.println("[Challenge02-Java] Total invoice jatuh tempo (Due Date <= "
				+ today.format(TABLE_AND_CSV_DATE_FMT) + "): " + dueRows.size());
		Assert.assertFalse(dueRows.isEmpty(), "Tidak ditemukan invoice yang jatuh tempo (Due Date <= hari ini).");

		// 3. Download paralel + ROI crop & upscale 2x per template (deteksi instan berdasarkan dimensi gambar)
		List<PreparedInvoice> prepared = downloadAndPrepareRoiCrops(dueRows);

		// 4. Jalankan batch OCR pada seluruh potongan ROI dalam 1 kali kirim ke WinRT OCR daemon yang sudah warm!
		List<Path> allRoiPaths = new ArrayList<>();
		for (PreparedInvoice p : prepared) {
			allRoiPaths.addAll(p.roiPaths);
		}
		Map<Path, List<String>> roiOcrMap = runBatchOcr(allRoiPaths);

		// 5. Parse hasil ROI & kumpulkan invoice yang butuh fallback full-image OCR (jika ada)
		ParsedInvoice[] parsedResults = new ParsedInvoice[dueRows.size()];
		List<Integer> fallbackIndices = new ArrayList<>();
		List<Path> fallbackFullPaths = new ArrayList<>();

		for (int i = 0; i < prepared.size(); i++) {
			PreparedInvoice p = prepared.get(i);
			ParsedInvoice parsed = tryParseFromRoi(p, roiOcrMap);
			if (parsed != null) {
				parsedResults[i] = parsed;
			} else {
				fallbackIndices.add(i);
				Path fullPng = saveFullUpscaledImage(p.image, tmpDir.resolve("full_" + i + ".png"));
				fallbackFullPaths.add(fullPng);
			}
		}

		if (!fallbackIndices.isEmpty()) {
			System.out.println("[Challenge02-Java] Menjalankan fallback full-image OCR untuk " + fallbackIndices.size() + " invoice...");
			Map<Path, List<String>> fullOcrMap = runBatchOcr(fallbackFullPaths);
			for (int k = 0; k < fallbackIndices.size(); k++) {
				int idx = fallbackIndices.get(k);
				List<String> lines = fullOcrMap.getOrDefault(fallbackFullPaths.get(k), Collections.emptyList());
				parsedResults[idx] = parseFullInvoiceText(lines, dueRows.get(idx).invoiceUrl);
			}
		}

		// 6. Generate CSV 100% identik dengan example.csv
		List<String> csvLines = new ArrayList<>();
		csvLines.add("ID,DueDate,InvoiceNo,InvoiceDate,CompanyName,TotalDue");
		for (int i = 0; i < dueRows.size(); i++) {
			InvoiceRow row = dueRows.get(i);
			ParsedInvoice parsed = parsedResults[i];
			String csvRow = String.join(",",
					row.id,
					row.dueDateText,
					parsed.invoiceNo,
					parsed.invoiceDate,
					parsed.companyName,
					parsed.totalDue);
			csvLines.add(csvRow);
			System.out.println("[Challenge02-Java] Row " + (i + 1) + ": " + csvRow);
		}

		File csvFile = writeCsvFile(outputCsvPath, csvLines);

		// 7. Upload CSV (sudah berada di halaman terakhir sehingga #submit terlihat)
		wait.until(ExpectedConditions.visibilityOfElementLocated(By.id("submit")));
		driver.findElement(By.cssSelector("#submit input[type='file']")).sendKeys(csvFile.getAbsolutePath());

		// 8. Verifikasi hasil lulus (CONGRATS!)
		wait.until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".success-container")));
		String badge = driver.findElement(By.cssSelector(".success-badge")).getText().trim();
		String score = driver.findElement(By.cssSelector(".success-score")).getText().trim();
		System.out.println("======================================================================");
		System.out.println("[Challenge02-Java] STATUS : " + badge);
		System.out.println("[Challenge02-Java] HASIL  : " + score);
		System.out.println("======================================================================");

		Assert.assertEquals(badge.toUpperCase(Locale.ROOT), "CONGRATS!", "Challenge 02 belum lulus: " + score);
	}

	@AfterTest
	public void afterTest() {
		if (ocrDaemon != null) {
			ocrDaemon.close();
		}
		if ("false".equalsIgnoreCase(System.getenv("KEEP_OPEN"))) {
			if (driver != null) {
				driver.quit();
			}
		} else {
			System.out.println("[Challenge02-Java] Browser sengaja dibiarkan terbuka agar skor dan waktu dapat di-screenshot.");
		}
	}

	// =========================================================================
	// Ekstraksi Instan Seluruh Baris DataTables + Filter Due Date <= Hari Ini
	// =========================================================================

	@SuppressWarnings("unchecked")
	private List<InvoiceRow> collectDueInvoiceRowsInstant(LocalDate today) {
		List<InvoiceRow> dueRows = new ArrayList<>();

		Object rawObj = js.executeScript(
			"const $ = window.jQuery;" +
			"if ($ && $.fn && $.fn.dataTable && $.fn.dataTable.isDataTable('#tableSandbox')) {" +
			"  const dt = $('#tableSandbox').DataTable();" +
			"  const rows = dt.rows().nodes().toArray().map(tr => {" +
			"    const tds = tr.querySelectorAll('td');" +
			"    const a = tds[3] ? tds[3].querySelector('a') : null;" +
			"    return [tds[1] ? tds[1].textContent.trim() : '', tds[2] ? tds[2].textContent.trim() : '', a ? a.href : ''];" +
			"  });" +
			"  dt.page('last').draw('page');" +
			"  return rows;" +
			"}" +
			"return null;"
		);

		if (rawObj instanceof List<?>) {
			List<List<String>> rows = (List<List<String>>) rawObj;
			for (List<String> r : rows) {
				if (r.size() < 3 || r.get(0).isEmpty() || r.get(1).isEmpty() || r.get(2).isEmpty()) {
					continue;
				}
				LocalDate dueDate = LocalDate.parse(r.get(1), TABLE_AND_CSV_DATE_FMT);
				if (!dueDate.isAfter(today)) {
					dueRows.add(new InvoiceRow(r.get(0), r.get(1), r.get(2)));
				}
			}
			return dueRows;
		}

		// Fallback jika DataTables API tidak tersedia: iterasi pagination cepat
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
	// Download Paralel + Deteksi Template + ROI Crop (2x Grayscale Upscale)
	// =========================================================================

	private List<PreparedInvoice> downloadAndPrepareRoiCrops(List<InvoiceRow> rows) throws Exception {
		int poolSize = Math.min(Math.max(rows.size(), 1), 6);
		ExecutorService pool = Executors.newFixedThreadPool(poolSize);
		List<Future<PreparedInvoice>> futures = new ArrayList<>();

		try {
			for (int i = 0; i < rows.size(); i++) {
				final int idx = i;
				final InvoiceRow row = rows.get(i);
				futures.add(pool.submit(new Callable<PreparedInvoice>() {
					@Override
					public PreparedInvoice call() throws Exception {
						HttpRequest req = HttpRequest.newBuilder()
								.uri(URI.create(row.invoiceUrl))
								.timeout(Duration.ofSeconds(15))
								.GET()
								.build();
						HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
						if (resp.statusCode() != 200) {
							throw new IllegalStateException("Gagal download invoice (" + resp.statusCode() + "): " + row.invoiceUrl);
						}

						BufferedImage src = ImageIO.read(new ByteArrayInputStream(resp.body()));
						if (src == null) {
							throw new IllegalStateException("Gagal decode gambar invoice: " + row.invoiceUrl);
						}

						boolean isTemplate1 = src.getWidth() > 800 && src.getHeight() < 1100;
						// Gabungkan seluruh ROI per invoice menjadi 1 strip vertikal mungil (3x lebih sedikit call WinRT OCR!)
						Path stripPath = saveCompositeRoiStrip(src, isTemplate1, tmpDir.resolve("strip_" + idx + ".png"));
						List<Path> roiPaths = Collections.singletonList(stripPath);

						return new PreparedInvoice(src, isTemplate1, roiPaths);
					}
				}));
			}

			List<PreparedInvoice> results = new ArrayList<>(rows.size());
			for (Future<PreparedInvoice> f : futures) {
				results.add(f.get());
			}
			return results;
		} finally {
			pool.shutdownNow();
		}
	}

	private static Path saveCompositeRoiStrip(BufferedImage src, boolean isTemplate1, Path outPath) throws Exception {
		int scale = 2;
		int pad = 16;
		BufferedImage out;
		if (isTemplate1) {
			out = new BufferedImage(320 * scale + pad * 2, (28 + 148) * scale + pad * 3, BufferedImage.TYPE_BYTE_GRAY);
			Graphics2D g = out.createGraphics();
			try {
				g.setColor(Color.WHITE);
				g.fillRect(0, 0, out.getWidth(), out.getHeight());
				g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
				g.drawImage(src.getSubimage(45, 174, 320, 28), pad, pad, 320 * scale, 28 * scale, null);
				g.drawImage(src.getSubimage(480, 74, 320, 148), pad, pad * 2 + 28 * scale, 320 * scale, 148 * scale, null);
			} finally {
				g.dispose();
			}
		} else {
			out = new BufferedImage(350 * scale + pad * 2, (48 + 50 + 85) * scale + pad * 4, BufferedImage.TYPE_BYTE_GRAY);
			Graphics2D g = out.createGraphics();
			try {
				g.setColor(Color.WHITE);
				g.fillRect(0, 0, out.getWidth(), out.getHeight());
				g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
				g.drawImage(src.getSubimage(45, 50, 350, 48), pad, pad, 350 * scale, 48 * scale, null);
				g.drawImage(src.getSubimage(560, 92, 205, 50), pad, pad * 2 + 48 * scale, 205 * scale, 50 * scale, null);
				g.drawImage(src.getSubimage(610, 615, 145, 85), pad, pad * 3 + (48 + 50) * scale, 145 * scale, 85 * scale, null);
			} finally {
				g.dispose();
			}
		}
		ImageIO.write(out, "png", outPath.toFile());
		return outPath;
	}

	private static Path saveFullUpscaledImage(BufferedImage src, Path outPath) throws Exception {
		int newW = src.getWidth() * 2;
		int newH = src.getHeight() * 2;
		BufferedImage scaled = new BufferedImage(newW, newH, BufferedImage.TYPE_BYTE_GRAY);
		Graphics2D g2d = scaled.createGraphics();
		try {
			g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
			g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
			g2d.drawImage(src, 0, 0, newW, newH, null);
		} finally {
			g2d.dispose();
		}
		ImageIO.write(scaled, "png", outPath.toFile());
		return outPath;
	}

	// =========================================================================
	// Batch OCR via Persistent Warm Windows OCR Daemon (+ Fallback Tesseract CLI)
	// =========================================================================

	private Map<Path, List<String>> runBatchOcr(List<Path> imagePaths) throws Exception {
		if (ocrDaemon != null) {
			return ocrDaemon.recognizeBatch(imagePaths);
		}
		return runTesseractFallbackOcr(imagePaths);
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
				throw new IllegalStateException("Tesseract CLI gagal (exit " + exit + ").");
			}
			results.put(img, lines);
		}
		return results;
	}

	// =========================================================================
	// Parsing & Validasi Ketat (ROI Primary + Full-Image Fallback)
	// =========================================================================

	private ParsedInvoice tryParseFromRoi(PreparedInvoice prep, Map<Path, List<String>> ocrMap) {
		try {
			List<String> lines = ocrMap.getOrDefault(prep.roiPaths.get(0), Collections.emptyList());
			if (lines.isEmpty()) {
				return null;
			}
			String allText = String.join("\n", lines);
			String companyName = lines.get(0).replaceAll("(?i)\\s+(?:INVOICE|Balance\\s+Due)\\b.*$", "").trim();
			String invoiceNo = extractInvoiceNo(allText);
			String invoiceDate = extractInvoiceDate(allText);
			String totalDue = extractTotalFromText(lines, !prep.isTemplate1);

			if (isValidParsed(invoiceNo, invoiceDate, companyName, totalDue)) {
				return new ParsedInvoice(invoiceNo, invoiceDate, companyName, totalDue);
			}
		} catch (Exception ignored) {
		}
		return null;
	}

	private ParsedInvoice parseFullInvoiceText(List<String> lines, String sourceUrl) {
		String fullText = String.join("\n", lines);
		String companyName = extractCompanyNameFull(lines);
		String invoiceNo = extractInvoiceNo(fullText);
		String invoiceDate = extractInvoiceDate(fullText);
		String totalDue = extractTotalFromText(lines, false);

		if (!isValidParsed(invoiceNo, invoiceDate, companyName, totalDue)) {
			throw new IllegalStateException("Fallback OCR tidak lengkap untuk " + sourceUrl
					+ " -> company=" + companyName + ", no=" + invoiceNo
					+ ", date=" + invoiceDate + ", total=" + totalDue + "\nRaw OCR:\n" + fullText);
		}
		return new ParsedInvoice(invoiceNo, invoiceDate, companyName, totalDue);
	}

	private static boolean isValidParsed(String no, String date, String company, String total) {
		return company != null && company.length() > 2
				&& no != null && no.matches("\\d{3,}")
				&& date != null && date.matches("\\d{2}-\\d{2}-\\d{4}")
				&& total != null && total.matches("\\d+\\.\\d{2}");
	}

	private static String extractCompanyNameFull(List<String> lines) {
		for (int i = 1; i < lines.size(); i++) {
			String curr = lines.get(i);
			if (curr.toLowerCase(Locale.ROOT).startsWith("bill to")
					|| curr.toLowerCase(Locale.ROOT).startsWith("att:")) {
				break;
			}
			if (PATTERN_STREET_ADDRESS.matcher(curr).matches()) {
				String candidate = lines.get(i - 1).replaceAll("(?i)\\s+(?:INVOICE|Balance\\s+Due)\\b.*$", "").trim();
				if (!candidate.isEmpty() && !candidate.equalsIgnoreCase("INVOICE")) {
					return candidate;
				}
			}
		}
		return "";
	}

	private static String extractInvoiceNo(String text) {
		Matcher m2 = PATTERN_INVOICE_NO_T2.matcher(text);
		if (m2.find()) {
			return m2.group(1);
		}
		Matcher m1 = PATTERN_INVOICE_NO_T1.matcher(text);
		if (m1.find()) {
			return m1.group(1);
		}
		return "";
	}

	private static String extractInvoiceDate(String text) {
		Matcher mdIso = PATTERN_ISO_DATE.matcher(text);
		if (mdIso.find()) {
			LocalDate dt = LocalDate.parse(mdIso.group(1), ISO_DATE_FMT);
			return dt.format(TABLE_AND_CSV_DATE_FMT);
		}
		Matcher mdTxt = PATTERN_TEXT_DATE.matcher(text);
		if (mdTxt.find()) {
			String normalized = mdTxt.group(1).replaceAll("\\s+", " ") + ", " + mdTxt.group(2);
			LocalDate dt = LocalDate.parse(normalized, TEXT_MONTH_DATE_FMT);
			return dt.format(TABLE_AND_CSV_DATE_FMT);
		}
		return "";
	}

	private static String extractTotalFromText(List<String> lines, boolean requireSumCheck) {
		List<Double> amounts = new ArrayList<>();
		for (String line : lines) {
			if (line.contains("#") || line.toLowerCase(Locale.ROOT).startsWith("po ")) {
				continue;
			}
			Matcher m = PATTERN_DECIMAL_AMOUNT.matcher(line);
			while (m.find()) {
				Double val = parseCurrency(m.group(1));
				if (val != null && val > 0) {
					amounts.add(val);
				}
			}
		}

		if (amounts.size() >= 3) {
			double total = amounts.get(amounts.size() - 1);
			double tax = amounts.get(amounts.size() - 2);
			double subtotal = amounts.get(amounts.size() - 3);
			if (Math.abs((subtotal + tax) - total) <= 0.02) {
				return String.format(Locale.US, "%.2f", total);
			}
		}

		if (requireSumCheck) {
			return "";
		}

		if (!amounts.isEmpty()) {
			return String.format(Locale.US, "%.2f", amounts.get(amounts.size() - 1));
		}
		return "";
	}

	private static Double parseCurrency(String raw) {
		if (raw == null) {
			return null;
		}
		String cleaned = raw.replaceAll("[\\s$€£]", "").replace('O', '0').replace('o', '0');
		int lastDot = cleaned.lastIndexOf('.');
		if (lastDot != -1) {
			String intPart = cleaned.substring(0, lastDot).replaceAll("[.,]", "");
			String decPart = cleaned.substring(lastDot + 1).replaceAll("[.,]", "");
			cleaned = intPart + "." + decPart;
		} else {
			cleaned = cleaned.replace(",", "");
		}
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
	// Persistent Pre-Warmed Windows Built-in OCR Daemon (Zero Cold-Start!)
	// =========================================================================

	private static final class PersistentWinOcrDaemon {
		private final Process proc;
		private final BufferedWriter stdin;
		private final BufferedReader stdout;

		PersistentWinOcrDaemon(Path workDir) throws Exception {
			Path dummyPng = workDir.resolve("warmup.png");
			BufferedImage dummy = new BufferedImage(32, 32, BufferedImage.TYPE_BYTE_GRAY);
			Graphics2D g = dummy.createGraphics();
			g.setColor(Color.WHITE);
			g.fillRect(0, 0, 32, 32);
			g.dispose();
			ImageIO.write(dummy, "png", dummyPng.toFile());

			Path scriptFile = workDir.resolve("win_ocr_daemon.ps1");
			String psScript =
				"$OutputEncoding = [System.Text.Encoding]::UTF8\n" +
				"[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n" +
				"[Console]::InputEncoding = [System.Text.Encoding]::UTF8\n" +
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
				"Function OcrOne($p) {\n" +
				"  $sf = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($p)) ([Windows.Storage.StorageFile])\n" +
				"  $stream = Await ($sf.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])\n" +
				"  try {\n" +
				"    $dec = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])\n" +
				"    $bmp = Await ($dec.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])\n" +
				"    $res = Await ($ocr.RecognizeAsync($bmp)) ([Windows.Media.Ocr.OcrResult])\n" +
				"    return $res.Lines\n" +
				"  } finally { $stream.Dispose() }\n" +
				"}\n" +
				"# Warmup JIT + language model sebelum timer dimulai\n" +
				"$null = OcrOne '" + dummyPng.toAbsolutePath().toString().replace("'", "''") + "'\n" +
				"[Console]::Out.WriteLine('<<<READY>>>')\n" +
				"[Console]::Out.Flush()\n" +
				"while ($true) {\n" +
				"  $line = [Console]::In.ReadLine()\n" +
				"  if ($null -eq $line -or $line -eq 'EXIT') { break }\n" +
				"  $paths = $line -split '\\|'\n" +
				"  for ($i = 0; $i -lt $paths.Count; $i++) {\n" +
				"    [Console]::Out.WriteLine(\"<<<FILE:$i>>>\")\n" +
				"    foreach ($l in (OcrOne $paths[$i])) {\n" +
				"      [Console]::Out.WriteLine($l.Text)\n" +
				"    }\n" +
				"  }\n" +
				"  [Console]::Out.WriteLine('<<<BATCH_DONE>>>')\n" +
				"  [Console]::Out.Flush()\n" +
				"}\n";

			Files.write(scriptFile, psScript.getBytes(StandardCharsets.UTF_8));

			ProcessBuilder pb = new ProcessBuilder(
					"powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
					"-File", scriptFile.toAbsolutePath().toString());
			pb.redirectErrorStream(true);
			proc = pb.start();
			stdin = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
			stdout = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));

			String line;
			boolean ready = false;
			while ((line = stdout.readLine()) != null) {
				if ("<<<READY>>>".equals(line.trim())) {
					ready = true;
					break;
				}
			}
			if (!ready) {
				close();
				throw new IllegalStateException("WinRT OCR daemon gagal inisialisasi.");
			}
		}

		synchronized Map<Path, List<String>> recognizeBatch(List<Path> paths) throws Exception {
			StringBuilder req = new StringBuilder();
			for (int i = 0; i < paths.size(); i++) {
				if (i > 0) {
					req.append('|');
				}
				req.append(paths.get(i).toAbsolutePath().toString());
			}
			stdin.write(req.toString());
			stdin.newLine();
			stdin.flush();

			Map<Path, List<String>> results = new HashMap<>();
			List<String> current = null;
			String line;
			while ((line = stdout.readLine()) != null) {
				if ("<<<BATCH_DONE>>>".equals(line)) {
					break;
				}
				if (line.startsWith("<<<FILE:") && line.endsWith(">>>")) {
					int idx = Integer.parseInt(line.substring(8, line.length() - 3));
					current = new ArrayList<>();
					results.put(paths.get(idx), current);
				} else if (current != null && !line.trim().isEmpty()) {
					current.add(line.trim());
				}
			}
			return results;
		}

		void close() {
			try {
				stdin.write("EXIT");
				stdin.newLine();
				stdin.flush();
			} catch (Exception ignored) {
			}
			proc.destroyForcibly();
		}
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

	private static final class PreparedInvoice {
		final BufferedImage image;
		final boolean isTemplate1;
		final List<Path> roiPaths;

		PreparedInvoice(BufferedImage image, boolean isTemplate1, List<Path> roiPaths) {
			this.image = image;
			this.isTemplate1 = isTemplate1;
			this.roiPaths = roiPaths;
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
