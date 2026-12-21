package main;

import java.io.File;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.StaleElementReferenceException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.testng.Assert;
import org.testng.annotations.AfterTest;
import org.testng.annotations.BeforeTest;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Challenge 01: The Automation Challenge (https://www.theautomationchallenge.com/)
 *
 * Fitur utama:
 * - Membaca seluruh 50 baris dari data01/challenge.xlsx tanpa library eksternal tambahan
 *   (pure Java ZIP + XML parser) dengan akurasi format string 100%.
 * - Locator dinamis berbasis teks label yang sedang visible (tahan terhadap perubahan posisi,
 *   ukuran, id/class, dan layout acak di setiap klik Submit).
 * - Penanganan otomatis pop-up simulasi reCAPTCHA yang muncul acak di tengah proses.
 * - Sinkronisasi berbasis perubahan state Round (tanpa Thread.sleep berlebihan).
 */
public class Challenge01 {

	private static final String TARGET_URL = "https://www.theautomationchallenge.com/";
	private static final String EXCEL_PATH = "C:\\Users\\ASUS\\eclipse-workspace\\miniHackathon\\data01\\challenge.xlsx";

	// Opsional: isi kredensial akun theautomationchallenge.com Anda di sini atau lewat env var
	// CH01_EMAIL & CH01_PASSWORD agar login otomatis sebelum klik Start.
	// Jika kosong, skrip akan menunggu Anda login secara manual di browser Chrome lalu otomatis jalan.
	private static final String LOGIN_EMAIL = System.getenv("CH01_EMAIL") != null ? System.getenv("CH01_EMAIL") : "";
	private static final String LOGIN_PASSWORD = System.getenv("CH01_PASSWORD") != null ? System.getenv("CH01_PASSWORD") : "";

	private static final String[] FIELD_LABELS = {
		"Company Name",
		"Address",
		"EIN",
		"Sector",
		"Automation Tool",
		"Annual Saving",
		"Date"
	};

	// JS dinamis: mencari 7 input yang sedang visible berdasarkan teks label visible-nya
	// (prioritas: container .Group terkecil yang memuat tepat 1 input visible, fallback: jarak terdekat),
	// sekaligus menemukan tombol Submit yang sedang visible dalam 1 kali eksekusi JS.
	private static final String JS_FIND_ACTIVE_FIELDS_AND_SUBMIT =
		"const labels = arguments[0];" +
		"const isVisible = (el) => {" +
		"  if (!el) return false;" +
		"  const style = window.getComputedStyle(el);" +
		"  if (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity) === 0) return false;" +
		"  const r = el.getBoundingClientRect();" +
		"  return r.width > 0 && r.height > 0;" +
		"};" +
		"const inPopup = (el) => !!el.closest('.Popup');" +
		"const visibleInputs = Array.from(document.querySelectorAll('input')).filter(i => " +
		"  isVisible(i) && !inPopup(i) && i.type !== 'password' && i.type !== 'email' && i.type !== 'hidden' && i.type !== 'checkbox'" +
		");" +
		"const visibleContents = Array.from(document.querySelectorAll('div.content, label')).filter(el => isVisible(el) && !inPopup(el));" +
		"const usedInputs = new Set();" +
		"const result = [];" +
		"for (const lbl of labels) {" +
		"  const labelEl = visibleContents.find(el => (el.textContent || '').trim() === lbl);" +
		"  let matched = null;" +
		"  if (labelEl) {" +
		"    let cur = labelEl.parentElement;" +
		"    for (let depth = 0; depth < 6 && cur; depth++) {" +
		"      const inside = visibleInputs.filter(i => cur.contains(i) && !usedInputs.has(i));" +
		"      if (inside.length === 1) { matched = inside[0]; break; }" +
		"      if (inside.length > 1) {" +
		"        const lr = labelEl.getBoundingClientRect();" +
		"        const lcx = lr.left + lr.width / 2, lcy = lr.top + lr.height / 2;" +
		"        let best = null, bestDist = Infinity;" +
		"        for (const inp of inside) {" +
		"          const ir = inp.getBoundingClientRect();" +
		"          const dx = (ir.left + ir.width / 2) - lcx;" +
		"          const dy = (ir.top + ir.height / 2) - lcy;" +
		"          const d = dx * dx + dy * dy;" +
		"          if (d < bestDist) { bestDist = d; best = inp; }" +
		"        }" +
		"        matched = best; break;" +
		"      }" +
		"      cur = cur.parentElement;" +
		"    }" +
		"    if (!matched) {" +
		"      const lr = labelEl.getBoundingClientRect();" +
		"      const lcx = lr.left + lr.width / 2, lcy = lr.top + lr.height / 2;" +
		"      let best = null, bestDist = Infinity;" +
		"      for (const inp of visibleInputs) {" +
		"        if (usedInputs.has(inp)) continue;" +
		"        const ir = inp.getBoundingClientRect();" +
		"        const dx = (ir.left + ir.width / 2) - lcx;" +
		"        const dy = (ir.top + ir.height / 2) - lcy;" +
		"        const d = dx * dx + dy * dy;" +
		"        if (d < bestDist) { bestDist = d; best = inp; }" +
		"      }" +
		"      matched = best;" +
		"    }" +
		"  }" +
		"  if (matched) usedInputs.add(matched);" +
		"  result.push(matched);" +
		"}" +
		"const submitBtn = Array.from(document.querySelectorAll('button')).find(b => isVisible(b) && !inPopup(b) && (b.innerText || '').trim().toLowerCase() === 'submit') || null;" +
		"result.push(submitBtn);" +
		"return result;";

	private WebDriver driver;
	private JavascriptExecutor js;
	private WebDriverWait wait;
	private int completedRows = 0;

	@BeforeTest
	public void beforeTest() {
		ChromeOptions options = new ChromeOptions();
		options.addArguments("--start-maximized");
		options.addArguments("--disable-notifications");

		driver = new ChromeDriver(options);
		js = (JavascriptExecutor) driver;
		wait = new WebDriverWait(driver, Duration.ofSeconds(20));

		driver.get(TARGET_URL);

		// Tunggu halaman Bubble selesai render tombol Start
		wait.until(d -> findVisibleButtonByText("Start") != null || findVisibleButtonByText("Submit") != null);

		// Pastikan sudah login jika website memunculkan modal SIGN UP / LOGIN saat klik Start
		ensureLoggedInAndStartChallenge();
	}

	@DataProvider(name = "formData")
	public Object[][] dp() throws Exception {
		List<Map<String, String>> rows = readXlsxAsMaps(EXCEL_PATH);
		Assert.assertFalse(rows.isEmpty(), "Data Excel kosong: " + EXCEL_PATH);

		Object[][] data = new Object[rows.size()][7];
		for (int i = 0; i < rows.size(); i++) {
			Map<String, String> r = rows.get(i);
			data[i][0] = getVal(r, "company_name");
			data[i][1] = getVal(r, "company_address");
			data[i][2] = getVal(r, "employer_identification_number");
			data[i][3] = getVal(r, "sector");
			data[i][4] = getVal(r, "automation_tool");
			data[i][5] = getVal(r, "annual_automation_saving");
			data[i][6] = getVal(r, "date_of_first_project");
		}
		System.out.println("[Challenge01] Berhasil membaca " + data.length + " baris data dari Excel.");
		return data;
	}

	@Test(dataProvider = "formData")
	public void fillDynamicForm(
			String companyName,
			String address,
			String ein,
			String sector,
			String automationTool,
			String annualSaving,
			String date) {

		int targetRound = completedRows + 1;
		String[] values = {
			companyName,
			address,
			ein,
			sector,
			automationTool,
			annualSaving,
			date
		};

		// Cek & tutup simulasi pop-up reCAPTCHA jika muncul sebelum pengisian
		handleRecaptchaPopupIfPresent();

		// Retry ringan bila DOM berubah tepat saat pencarian elemen
		for (int attempt = 0; attempt < 3; attempt++) {
			try {
				handleRecaptchaPopupIfPresent();

				List<WebElement> elements = wait.until(d -> {
					handleRecaptchaPopupIfPresent();
					@SuppressWarnings("unchecked")
					List<WebElement> found = (List<WebElement>) js.executeScript(
							JS_FIND_ACTIVE_FIELDS_AND_SUBMIT, (Object) FIELD_LABELS);
					if (found == null || found.size() != 8) {
						return null;
					}
					for (WebElement el : found) {
						if (el == null) {
							return null;
						}
					}
					return found;
				});

				// Isi ketujuh field sesuai urutan FIELD_LABELS
				for (int i = 0; i < FIELD_LABELS.length; i++) {
					WebElement input = elements.get(i);
					String existing = input.getAttribute("value");
					if (existing != null && !existing.isEmpty()) {
						input.clear();
					}
					input.sendKeys(values[i]);
				}

				// Pastikan pop-up reCAPTCHA tidak menutupi tombol Submit
				handleRecaptchaPopupIfPresent();

				WebElement submitBtn = elements.get(7);
				submitBtn.click();

				// Tunggu proses submit selesai (Round bertambah / Congrats muncul / reCAPTCHA muncul lalu ditutup)
				waitForRoundAdvance(targetRound);
				completedRows = targetRound;
				return;

			} catch (StaleElementReferenceException e) {
				if (attempt == 2) {
					throw e;
				}
			}
		}
	}

	@AfterTest
	public void afterTest() {
		System.out.println("[Challenge01] Selesai memproses " + completedRows + " baris data.");
		System.out.println("[Challenge01] Browser sengaja dibiarkan terbuka agar skor dan waktu dapat di-screenshot.");
		// Tidak memanggil driver.quit() sesuai spesifikasi agar hasil bisa dilihat & di-screenshot
	}

	// =========================================================================
	// Helper: Login & Start Challenge
	// =========================================================================

	private void ensureLoggedInAndStartChallenge() {
		// Jika tombol Submit sudah visible (misal sesi sudah aktif), langsung lanjut
		if (findVisibleButtonByText("Submit") != null) {
			return;
		}

		// Jika belum login dan kredensial tersedia, lakukan login otomatis dulu sebelum Start
		if (findVisibleButtonByText("SIGN UP OR LOGIN") != null
				&& !LOGIN_EMAIL.isEmpty() && !LOGIN_PASSWORD.isEmpty()) {
			performAutoLogin();
		}

		// Klik Start
		WebElement startBtn = wait.until(d -> findVisibleButtonByText("Start"));
		startBtn.click();

		// Tunggu apakah langsung masuk challenge (tombol Submit muncul) atau muncul modal Sign up / Login
		WebDriverWait shortWait = new WebDriverWait(driver, Duration.ofSeconds(4));
		try {
			shortWait.until(d -> findVisibleButtonByText("Submit") != null
					|| findVisibleButtonByText("OR LOGIN") != null
					|| findVisibleButtonByText("LOG IN") != null);
		} catch (Exception ignored) {
		}

		// Jika modal Sign Up / Login muncul karena belum login
		if (findVisibleButtonByText("Submit") == null
				&& (findVisibleButtonByText("OR LOGIN") != null || findVisibleButtonByText("LOG IN") != null)) {
			if (!LOGIN_EMAIL.isEmpty() && !LOGIN_PASSWORD.isEmpty()) {
				submitLoginModal();
			} else {
				System.out.println("======================================================================");
				System.out.println("[Challenge01] Website membutuhkan Login/Sign Up sebelum timer Start berjalan.");
				System.out.println("[Challenge01] Silakan login di jendela Chrome yang terbuka (batas tunggu 3 menit).");
				System.out.println("[Challenge01] Atau set env var CH01_EMAIL & CH01_PASSWORD untuk login otomatis.");
				System.out.println("======================================================================");

				// Tunggu user selesai login (tombol SIGN UP OR LOGIN hilang atau Submit sudah muncul)
				WebDriverWait manualLoginWait = new WebDriverWait(driver, Duration.ofMinutes(3));
				manualLoginWait.until(d ->
						findVisibleButtonByText("Submit") != null
						|| (findVisibleButtonByText("SIGN UP OR LOGIN") == null
							&& findVisibleButtonByText("OR LOGIN") == null
							&& findVisibleButtonByText("LOG IN") == null
							&& findVisibleButtonByText("SIGN UP") == null));
			}

			// Setelah login selesai, klik Start jika tombol Submit belum aktif
			if (findVisibleButtonByText("Submit") == null) {
				WebElement startAfterLogin = wait.until(d -> findVisibleButtonByText("Start"));
				startAfterLogin.click();
			}
		}

		// Pastikan tombol Submit pertama sudah visible sebelum @Test dimulai
		wait.until(d -> findVisibleButtonByText("Submit") != null);
		System.out.println("[Challenge01] Challenge dimulai! Timer aktif, memproses 50 baris data...");
	}

	private void performAutoLogin() {
		WebElement signUpOrLogin = findVisibleButtonByText("SIGN UP OR LOGIN");
		if (signUpOrLogin != null) {
			signUpOrLogin.click();
			wait.until(d -> findVisibleButtonByText("OR LOGIN") != null || findVisibleButtonByText("LOG IN") != null);
			submitLoginModal();
		}
	}

	private void submitLoginModal() {
		WebElement orLogin = findVisibleButtonByText("OR LOGIN");
		if (orLogin != null) {
			orLogin.click();
		}
		WebElement loginBtn = wait.until(d -> findVisibleButtonByText("LOG IN"));

		WebElement emailInput = wait.until(d -> findVisibleInputByType("email"));
		WebElement passInput = wait.until(d -> findVisibleInputByType("password"));
		emailInput.clear();
		emailInput.sendKeys(LOGIN_EMAIL);
		passInput.clear();
		passInput.sendKeys(LOGIN_PASSWORD);
		loginBtn.click();

		// Tunggu hingga modal login tertutup dan tombol SIGN UP OR LOGIN hilang
		wait.until(d -> findVisibleButtonByText("SIGN UP OR LOGIN") == null
				&& findVisibleButtonByText("LOG IN") == null);
	}

	// =========================================================================
	// Helper: Simulasi Pop-up reCAPTCHA & Sinkronisasi Round
	// =========================================================================

	/**
	 * Mengecek keberadaan pop-up simulasi reCAPTCHA khas theautomationchallenge.com
	 * (Popup Bubble berisi gambar ReCaptcha.PNG dan tombol "presentation").
	 * Jika muncul, otomatis mengklik tombol verifikasi dan menunggu animasi pop-up selesai tertutup.
	 */
	private boolean handleRecaptchaPopupIfPresent() {
		WebElement recaptchaBtn = (WebElement) js.executeScript(
			"const isVisible = (el) => {" +
			"  if (!el) return false;" +
			"  const s = window.getComputedStyle(el);" +
			"  if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;" +
			"  const r = el.getBoundingClientRect();" +
			"  return r.width > 0 && r.height > 0;" +
			"};" +
			"// 1. Cek tombol simulasi 'presentation' yang sedang terlihat\n" +
			"const pres = Array.from(document.querySelectorAll('button')).find(" +
			"  b => isVisible(b) && (b.textContent || '').trim().toLowerCase() === 'presentation'" +
			");" +
			"if (pres) return pres;" +
			"// 2. Fallback: cek tombol di dalam .Popup yang berisi teks reCAPTCHA\n" +
			"const popups = Array.from(document.querySelectorAll('.Popup')).filter(isVisible);" +
			"for (const p of popups) {" +
			"  const txt = (p.innerText || '').toLowerCase();" +
			"  const hasImg = !!p.querySelector('img[src*=\"ReCaptcha\"], img[src*=\"recaptcha\"]');" +
			"  if (txt.includes('recaptcha') || txt.includes('not a robot') || hasImg) {" +
			"    const btn = Array.from(p.querySelectorAll('button')).find(isVisible);" +
			"    if (btn) return btn;" +
			"  }" +
			"}" +
			"return null;"
		);

		if (recaptchaBtn != null) {
			System.out.println("[Challenge01] Simulasi pop-up reCAPTCHA terdeteksi -> klik otomatis...");
			try {
				recaptchaBtn.click();
			} catch (Exception e) {
				js.executeScript("arguments[0].click();", recaptchaBtn);
			}

			// Animasi Bubble Popup ReCaptcha berlangsung ~2.3 detik sebelum HideElement dieksekusi
			WebDriverWait popupWait = new WebDriverWait(driver, Duration.ofSeconds(10), Duration.ofMillis(50));
			popupWait.until(d -> Boolean.TRUE.equals(js.executeScript(
				"const isVisible = (el) => {" +
				"  if (!el) return false;" +
				"  const s = window.getComputedStyle(el);" +
				"  if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;" +
				"  const r = el.getBoundingClientRect();" +
				"  return r.width > 0 && r.height > 0;" +
				"};" +
				"const popups = Array.from(document.querySelectorAll('.Popup')).filter(p => {" +
				"  if (!isVisible(p)) return false;" +
				"  const txt = (p.innerText || '').toLowerCase();" +
				"  const hasImg = !!p.querySelector('img[src*=\"ReCaptcha\"], img[src*=\"recaptcha\"]');" +
				"  return txt.includes('recaptcha') || txt.includes('not a robot') || hasImg;" +
				"});" +
				"return popups.length === 0;"
			)));
			System.out.println("[Challenge01] Pop-up simulasi reCAPTCHA berhasil ditutup.");
			return true;
		}
		return false;
	}

	private void waitForRoundAdvance(int submittedRowNumber) {
		final int nextRound = submittedRowNumber + 1;
		WebDriverWait roundWait = new WebDriverWait(driver, Duration.ofSeconds(15), Duration.ofMillis(25));
		roundWait.until(d -> {
			handleRecaptchaPopupIfPresent();

			Boolean advanced = (Boolean) js.executeScript(
				"const submitted = arguments[0];" +
				"const nextRound = arguments[1];" +
				"const isVisible = (el) => {" +
				"  if (!el) return false;" +
				"  const s = window.getComputedStyle(el);" +
				"  if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;" +
				"  const r = el.getBoundingClientRect();" +
				"  return r.width > 0 && r.height > 0;" +
				"};" +
				"const buttons = Array.from(document.querySelectorAll('button')).filter(isVisible);" +
				"// Setelah submit baris ke-N (1..49), tombol progress berubah dari 'Round N of 50' -> 'Round (N+1) of 50'\n" +
				"if (submitted < 50) {" +
				"  const expectedNext = 'round ' + nextRound + ' of 50';" +
				"  if (buttons.some(b => (b.innerText || '').trim().toLowerCase() === expectedNext)) return true;" +
				"  const legacyRound = 'round ' + submitted;" +
				"  if (buttons.some(b => (b.innerText || '').trim().toLowerCase() === legacyRound)) return true;" +
				"  return false;" +
				"}" +
				"// Setelah submit baris ke-50, cek apakah tombol Submit hilang atau layar hasil (Congrats/Success Rate) muncul\n" +
				"const hasSubmit = buttons.some(b => (b.innerText || '').trim().toLowerCase() === 'submit');" +
				"if (!hasSubmit) return true;" +
				"const bodyTxt = (document.body.innerText || '').toLowerCase();" +
				"if (bodyTxt.includes('success rate') || bodyTxt.includes('congrat') || bodyTxt.includes('certificate') || bodyTxt.includes('try again')) return true;" +
				"return false;",
				submittedRowNumber,
				nextRound
			);
			return Boolean.TRUE.equals(advanced);
		});

		// Cek sekali lagi bila pop-up reCAPTCHA baru saja muncul tepat setelah Round bertambah
		handleRecaptchaPopupIfPresent();
	}

	private WebElement findVisibleButtonByText(String exactText) {
		return (WebElement) js.executeScript(
			"const target = arguments[0].toLowerCase();" +
			"const isVisible = (el) => {" +
			"  if (!el) return false;" +
			"  const s = window.getComputedStyle(el);" +
			"  if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;" +
			"  const r = el.getBoundingClientRect();" +
			"  return r.width > 0 && r.height > 0;" +
			"};" +
			"return Array.from(document.querySelectorAll('button')).find(" +
			"  b => isVisible(b) && (b.innerText || '').trim().toLowerCase() === target" +
			") || null;",
			exactText
		);
	}

	private WebElement findVisibleInputByType(String inputType) {
		return (WebElement) js.executeScript(
			"const t = arguments[0].toLowerCase();" +
			"const isVisible = (el) => {" +
			"  if (!el) return false;" +
			"  const s = window.getComputedStyle(el);" +
			"  if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;" +
			"  const r = el.getBoundingClientRect();" +
			"  return r.width > 0 && r.height > 0;" +
			"};" +
			"return Array.from(document.querySelectorAll('input')).find(" +
			"  i => isVisible(i) && (i.type || '').toLowerCase() === t" +
			") || null;",
			inputType
		);
	}

	// =========================================================================
	// Pure-Java XLSX Reader (Zero external dependency, format string 100% utuh)
	// =========================================================================

	private static String getVal(Map<String, String> row, String header) {
		String v = row.get(header);
		return v != null ? v.trim() : "";
	}

	private static List<Map<String, String>> readXlsxAsMaps(String filePath) throws Exception {
		File file = new File(filePath);
		if (!file.exists()) {
			throw new IllegalStateException("File Excel tidak ditemukan: " + filePath);
		}

		List<String> sharedStrings = new ArrayList<>();
		List<Map<String, String>> result = new ArrayList<>();

		DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
		dbf.setNamespaceAware(false);
		DocumentBuilder db = dbf.newDocumentBuilder();

		try (ZipFile zip = new ZipFile(file)) {
			// 1. Baca xl/sharedStrings.xml
			ZipEntry ssEntry = zip.getEntry("xl/sharedStrings.xml");
			if (ssEntry != null) {
				try (InputStream is = zip.getInputStream(ssEntry)) {
					Document doc = db.parse(is);
					NodeList siNodes = doc.getElementsByTagName("si");
					for (int i = 0; i < siNodes.getLength(); i++) {
						Element si = (Element) siNodes.item(i);
						NodeList tNodes = si.getElementsByTagName("t");
						StringBuilder sb = new StringBuilder();
						for (int j = 0; j < tNodes.getLength(); j++) {
							sb.append(tNodes.item(j).getTextContent());
						}
						sharedStrings.add(sb.toString());
					}
				}
			}

			// 2. Baca xl/worksheets/sheet1.xml
			ZipEntry sheetEntry = zip.getEntry("xl/worksheets/sheet1.xml");
			if (sheetEntry == null) {
				throw new IllegalStateException("Worksheet sheet1.xml tidak ditemukan di " + filePath);
			}

			try (InputStream is = zip.getInputStream(sheetEntry)) {
				Document doc = db.parse(is);
				NodeList rowNodes = doc.getElementsByTagName("row");
				Map<Integer, String> headers = new HashMap<>();

				for (int r = 0; r < rowNodes.getLength(); r++) {
					Element rowEl = (Element) rowNodes.item(r);
					NodeList cellNodes = rowEl.getElementsByTagName("c");
					Map<Integer, String> rowCells = new HashMap<>();

					for (int c = 0; c < cellNodes.getLength(); c++) {
						Element cellEl = (Element) cellNodes.item(c);
						String ref = cellEl.getAttribute("r");
						int colIdx = columnRefToIndex(ref);
						String cellType = cellEl.getAttribute("t");
						String value = extractCellValue(cellEl, cellType, sharedStrings);
						rowCells.put(colIdx, value);
					}

					if (r == 0) {
						for (Map.Entry<Integer, String> entry : rowCells.entrySet()) {
							headers.put(entry.getKey(), entry.getValue().trim().toLowerCase());
						}
					} else {
						Map<String, String> rowMap = new HashMap<>();
						boolean hasData = false;
						for (Map.Entry<Integer, String> h : headers.entrySet()) {
							String val = rowCells.getOrDefault(h.getKey(), "");
							if (!val.trim().isEmpty()) {
								hasData = true;
							}
							rowMap.put(h.getValue(), val);
						}
						if (hasData) {
							result.add(rowMap);
						}
					}
				}
			}
		}

		return result;
	}

	private static String extractCellValue(Element cellEl, String cellType, List<String> sharedStrings) {
		if ("inlineStr".equals(cellType)) {
			NodeList tNodes = cellEl.getElementsByTagName("t");
			StringBuilder sb = new StringBuilder();
			for (int i = 0; i < tNodes.getLength(); i++) {
				sb.append(tNodes.item(i).getTextContent());
			}
			return sb.toString();
		}
		NodeList vNodes = cellEl.getElementsByTagName("v");
		if (vNodes.getLength() == 0) {
			return "";
		}
		String raw = vNodes.item(0).getTextContent();
		if ("s".equals(cellType)) {
			int idx = Integer.parseInt(raw.trim());
			return idx >= 0 && idx < sharedStrings.size() ? sharedStrings.get(idx) : "";
		}
		return raw;
	}

	private static int columnRefToIndex(String cellRef) {
		int col = 0;
		for (int i = 0; i < cellRef.length(); i++) {
			char ch = cellRef.charAt(i);
			if (ch >= 'A' && ch <= 'Z') {
				col = col * 26 + (ch - 'A' + 1);
			} else if (ch >= 'a' && ch <= 'z') {
				col = col * 26 + (ch - 'a' + 1);
			} else {
				break;
			}
		}
		return col - 1;
	}
}
