package main;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
 * Key Features & Speed Optimizations:
 * - Automated sign-up before clicking Start using a unique timestamped email
 *   (reads GMAIL_USER from a local .env file when present; no personal credentials hardcoded).
 * - Pre-loads all 50 rows from data01/challenge.xlsx into memory before the timer starts
 *   (pure-Java ZIP + XML parser, 100% display-format accuracy with zero extra dependencies).
 * - Single JavascriptExecutor call per row to map 7 visible labels -> active inputs,
 *   set values via native HTMLInputElement setter + input/change/blur events, and click Submit.
 * - Automatic handling of the random simulated reCAPTCHA modal and strict Round synchronization.
 */
public class Challenge01 {

	private static final String TARGET_URL = "https://www.theautomationchallenge.com/";
	private static final String EXCEL_PATH = "C:\\Users\\ASUS\\eclipse-workspace\\miniHackathon\\data01\\challenge.xlsx";
	private static final String ENV_PATH = "C:\\Users\\ASUS\\eclipse-workspace\\miniHackathon\\.env";

	private static final String[] FIELD_LABELS = {
		"Company Name",
		"Address",
		"EIN",
		"Sector",
		"Automation Tool",
		"Annual Saving",
		"Date"
	};

	// Single JS execution per row: locate 7 visible inputs via visible labels -> set value via native setter
	// + dispatch input/change/blur -> click Submit (reduces 9 WebDriver round-trips to 1 call)
	private static final String JS_FILL_AND_SUBMIT_ROW =
		"const labels = arguments[0];" +
		"const values = arguments[1];" +
		"const isVisible = (el) => {" +
		"  if (!el) return false;" +
		"  const s = window.getComputedStyle(el);" +
		"  if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;" +
		"  const r = el.getBoundingClientRect();" +
		"  return r.width > 0 && r.height > 0;" +
		"};" +
		"const inPopup = (el) => !!el.closest('.Popup');" +
		"const presBtn = Array.from(document.querySelectorAll('button')).find(" +
		"  b => isVisible(b) && (b.textContent || '').trim().toLowerCase() === 'presentation'" +
		");" +
		"if (presBtn) { presBtn.click(); }" +
		"const visibleInputs = Array.from(document.querySelectorAll('input')).filter(i => " +
		"  isVisible(i) && !inPopup(i) && !i.disabled && i.type !== 'password' && i.type !== 'email' && i.type !== 'hidden' && i.type !== 'checkbox'" +
		");" +
		"const visibleLabels = Array.from(document.querySelectorAll('div.content, label')).filter(el => isVisible(el) && !inPopup(el));" +
		"const submitBtn = Array.from(document.querySelectorAll('button')).find(" +
		"  b => isVisible(b) && !inPopup(b) && (b.innerText || '').trim().toLowerCase() === 'submit'" +
		") || null;" +
		"if (!submitBtn || visibleInputs.length < labels.length) return 'WAIT';" +
		"const used = new Set();" +
		"const matchedInputs = [];" +
		"for (const lbl of labels) {" +
		"  const labelEl = visibleLabels.find(el => (el.textContent || '').trim() === lbl);" +
		"  if (!labelEl) return 'WAIT';" +
		"  let matched = null;" +
		"  let cur = labelEl.parentElement;" +
		"  for (let depth = 0; depth < 6 && cur; depth++) {" +
		"    const inside = visibleInputs.filter(i => cur.contains(i) && !used.has(i));" +
		"    if (inside.length === 1) { matched = inside[0]; break; }" +
		"    if (inside.length > 1) {" +
		"      const lr = labelEl.getBoundingClientRect();" +
		"      const lcx = lr.left + lr.width / 2, lcy = lr.top + lr.height / 2;" +
		"      let best = null, bestDist = Infinity;" +
		"      for (const inp of inside) {" +
		"        const ir = inp.getBoundingClientRect();" +
		"        const dx = (ir.left + ir.width / 2) - lcx;" +
		"        const dy = (ir.top + ir.height / 2) - lcy;" +
		"        const d = dx * dx + dy * dy;" +
		"        if (d < bestDist) { bestDist = d; best = inp; }" +
		"      }" +
		"      matched = best; break;" +
		"    }" +
		"    cur = cur.parentElement;" +
		"  }" +
		"  if (!matched) {" +
		"    const lr = labelEl.getBoundingClientRect();" +
		"    const lcx = lr.left + lr.width / 2, lcy = lr.top + lr.height / 2;" +
		"    let best = null, bestDist = Infinity;" +
		"    for (const inp of visibleInputs) {" +
		"      if (used.has(inp)) continue;" +
		"      const ir = inp.getBoundingClientRect();" +
		"      const dx = (ir.left + ir.width / 2) - lcx;" +
		"      const dy = (ir.top + ir.height / 2) - lcy;" +
		"      const d = dx * dx + dy * dy;" +
		"      if (d < bestDist) { bestDist = d; best = inp; }" +
		"    }" +
		"    matched = best;" +
		"  }" +
		"  if (!matched) return 'WAIT';" +
		"  used.add(matched);" +
		"  matchedInputs.push(matched);" +
		"}" +
		"const valueSetter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;" +
		"for (let i = 0; i < matchedInputs.length; i++) {" +
		"  const inp = matchedInputs[i];" +
		"  inp.focus();" +
		"  valueSetter.call(inp, values[i]);" +
		"  inp.dispatchEvent(new Event('input', { bubbles: true }));" +
		"  inp.dispatchEvent(new Event('change', { bubbles: true }));" +
		"  inp.dispatchEvent(new Event('blur', { bubbles: true }));" +
		"}" +
		"submitBtn.click();" +
		"return 'SUBMITTED';";

	private WebDriver driver;
	private JavascriptExecutor js;
	private WebDriverWait wait;
	private Object[][] cachedRows;
	private int completedRows = 0;
	private long startNano;

	@BeforeTest
	public void beforeTest() throws Exception {
		// 1. Pre-load all 50 Excel rows into memory before opening the site and starting the timer
		cachedRows = loadExcelData();
		System.out.println("[Challenge01-Java] Pre-loaded " + cachedRows.length + " rows from " + EXCEL_PATH);

		ChromeOptions options = new ChromeOptions();
		options.addArguments("--start-maximized");
		options.addArguments("--disable-notifications");

		driver = new ChromeDriver(options);
		js = (JavascriptExecutor) driver;
		wait = new WebDriverWait(driver, Duration.ofSeconds(20), Duration.ofMillis(25));

		driver.get(TARGET_URL);

		// Wait for page readiness
		wait.until(d -> findVisibleButtonByText("Start") != null || findVisibleButtonByText("Submit") != null);

		// 2. Auto-Signup with a temporary unique account BEFORE clicking Start
		performAutoSignupIfNeeded();

		// 3. Click Start via JS (so the cursor does not hover over the Round/Reset button)
		if (findVisibleButtonByText("Submit") == null) {
			WebElement startBtn = wait.until(d -> findVisibleButtonByText("Start"));
			startNano = System.nanoTime();
			js.executeScript("arguments[0].click();", startBtn);
		} else {
			startNano = System.nanoTime();
		}

		wait.until(d -> findVisibleButtonByText("Submit") != null);
		System.out.println("[Challenge01-Java] Challenge started! Processing 50 rows...");
	}

	@DataProvider(name = "formData")
	public Object[][] dp() throws Exception {
		if (cachedRows == null) {
			cachedRows = loadExcelData();
		}
		return cachedRows;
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

		// Populate all 7 fields and click Submit in a single JS call (handles simulated reCAPTCHA non-blocking)
		WebDriverWait rowWait = new WebDriverWait(driver, Duration.ofSeconds(15), Duration.ofMillis(5));
		rowWait.until(d -> "SUBMITTED".equals(
				js.executeScript(JS_FILL_AND_SUBMIT_ROW, (Object) FIELD_LABELS, (Object) values)));

		waitForRoundAdvance(targetRound);
		completedRows = targetRound;
	}

	@AfterTest
	public void afterTest() {
		double elapsedSec = (System.nanoTime() - startNano) / 1_000_000_000.0;
		String resultSnippet = waitAndReadCompletionSummary();
		System.out.println("======================================================================");
		System.out.println(String.format("[Challenge01-Java] Completed %d rows in %.3f s",
				completedRows, elapsedSec));
		System.out.println("[Challenge01-Java] Result screen summary:\n" + resultSnippet);
		System.out.println("======================================================================");
		if ("false".equalsIgnoreCase(System.getenv("KEEP_OPEN"))) {
			if (driver != null) {
				driver.quit();
			}
		} else {
			System.out.println("[Challenge01-Java] Browser intentionally left open for screenshots.");
		}
	}

	// =========================================================================
	// Auto-Signup (No Hardcoded Personal Data)
	// =========================================================================

	private void performAutoSignupIfNeeded() {
		WebElement signUpOrLogin = findVisibleButtonByText("SIGN UP OR LOGIN");
		if (signUpOrLogin == null) {
			return;
		}

		long ts = System.currentTimeMillis();
		String gmailUser = loadGmailUserFromEnv();
		String email = !gmailUser.isEmpty()
				? gmailUser.replaceAll("(?i)@gmail\\.com$", "") + "+" + ts + "@gmail.com"
				: "nabil.auto." + ts + "@gmail.com";
		String password = "AutoRun#" + ts;

		System.out.println("[Challenge01-Java] Auto-Signup with temporary account: " + email);
		signUpOrLogin.click();

		wait.until(d -> findVisibleButtonByText("SIGN UP") != null);

		// Populate all 4 Sign-Up modal fields in one JS call
		js.executeScript(
			"const [fn, ln, em, pw] = arguments;" +
			"const isVisible = (el) => {" +
			"  if (!el || el.offsetParent === null) return false;" +
			"  const s = window.getComputedStyle(el);" +
			"  const r = el.getBoundingClientRect();" +
			"  return s.display !== 'none' && s.visibility !== 'hidden' && r.width > 0 && r.height > 0;" +
			"};" +
			"const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;" +
			"const fill = (el, val) => {" +
			"  el.focus(); setter.call(el, val);" +
			"  el.dispatchEvent(new Event('input', { bubbles: true }));" +
			"  el.dispatchEvent(new Event('change', { bubbles: true }));" +
			"  el.dispatchEvent(new Event('blur', { bubbles: true }));" +
			"};" +
			"const inputs = Array.from(document.querySelectorAll('input')).filter(isVisible);" +
			"fill(inputs.find(i => i.placeholder === 'First Name'), fn);" +
			"fill(inputs.find(i => i.placeholder === 'Last Name'), ln);" +
			"fill(inputs.find(i => i.type === 'email'), em);" +
			"fill(inputs.find(i => i.type === 'password'), pw);",
			"Muhammad Nabil", "Al Qadri", email, password
		);

		WebElement signUpBtn = findVisibleButtonByText("SIGN UP");
		Assert.assertNotNull(signUpBtn, "SIGN UP button not found.");
		signUpBtn.click();

		// Wait until session is active (Sign-Up modal closes and SIGN UP OR LOGIN button disappears)
		wait.until(d -> findVisibleButtonByText("SIGN UP") == null
				&& findVisibleButtonByText("SIGN UP OR LOGIN") == null);
		System.out.println("[Challenge01-Java] Auto-Signup succeeded! Session is active, ready to click Start.");
	}

	private static String loadGmailUserFromEnv() {
		String fromEnv = System.getenv("GMAIL_USER");
		if (fromEnv != null && !fromEnv.trim().isEmpty()) {
			return fromEnv.trim();
		}
		Path envFile = Paths.get(ENV_PATH);
		if (!Files.exists(envFile)) {
			return "";
		}
		try {
			List<String> lines = Files.readAllLines(envFile, StandardCharsets.UTF_8);
			for (String raw : lines) {
				String line = raw.trim();
				if (line.isEmpty() || line.startsWith("#")) {
					continue;
				}
				int eq = line.indexOf('=');
				if (eq <= 0) {
					continue;
				}
				String key = line.substring(0, eq).trim();
				String val = line.substring(eq + 1).trim().replaceAll("^[\"']|[\"']$", "");
				if ("GMAIL_USER".equals(key) && !val.isEmpty()) {
					return val;
				}
			}
		} catch (Exception ignored) {
		}
		return "";
	}

	// =========================================================================
	// Helper: Round Synchronization & Final Score Detection
	// =========================================================================

	private void waitForRoundAdvance(int submittedRowNumber) {
		final int nextRound = submittedRowNumber + 1;
		final int totalRows = cachedRows != null ? cachedRows.length : 50;
		WebDriverWait roundWait = new WebDriverWait(driver, Duration.ofSeconds(15), Duration.ofMillis(5));
		roundWait.until(d -> Boolean.TRUE.equals(js.executeScript(
			"const submitted = arguments[0], nextRound = arguments[1], total = arguments[2];" +
			"const isVisible = (el) => {" +
			"  if (!el) return false;" +
			"  const s = window.getComputedStyle(el);" +
			"  if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;" +
			"  const r = el.getBoundingClientRect();" +
			"  return r.width > 0 && r.height > 0;" +
			"};" +
			"const pres = Array.from(document.querySelectorAll('button')).find(" +
			"  b => isVisible(b) && (b.textContent || '').trim().toLowerCase() === 'presentation'" +
			");" +
			"if (pres) pres.click();" +
			"const buttons = Array.from(document.querySelectorAll('button')).filter(isVisible);" +
			"if (submitted < total) {" +
			"  const expectedNext = 'round ' + nextRound + ' of ' + total;" +
			"  if (buttons.some(b => (b.innerText || '').trim().toLowerCase() === expectedNext)) return true;" +
			"  const visibleInps = Array.from(document.querySelectorAll('input')).filter(i => isVisible(i) && !i.closest('.Popup') && i.type !== 'password' && i.type !== 'email');" +
			"  return visibleInps.length >= 7 && visibleInps.every(i => i.value === '');" +
			"}" +
			"const hasSubmit = buttons.some(b => (b.innerText || '').trim().toLowerCase() === 'submit');" +
			"if (!hasSubmit) return true;" +
			"const bodyTxt = (document.body.innerText || '').toLowerCase();" +
			"return bodyTxt.includes('your success rate is');",
			submittedRowNumber, nextRound, totalRows
		)));
	}

	private String waitAndReadCompletionSummary() {
		try {
			WebDriverWait endWait = new WebDriverWait(driver, Duration.ofSeconds(10), Duration.ofMillis(30));
			return endWait.until(d -> {
				String line = (String) js.executeScript(
					"const txt = document.body.innerText || '';" +
					"const m = txt.match(/Your success rate is[^\\n]+/i);" +
					"return m ? m[0].trim() : null;"
				);
				return line;
			});
		} catch (Exception e) {
			return "";
		}
	}

	private WebElement findVisibleButtonByText(String exactText) {
		return (WebElement) js.executeScript(
			"const target = arguments[0].toLowerCase();" +
			"const isVisible = (el) => {" +
			"  if (!el || el.offsetParent === null) return false;" +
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

	// =========================================================================
	// Pure-Java XLSX Reader (Zero external dependencies, exact string fidelity)
	// =========================================================================

	private Object[][] loadExcelData() throws Exception {
		List<Map<String, String>> rows = readXlsxAsMaps(EXCEL_PATH);
		Assert.assertFalse(rows.isEmpty(), "Excel data is empty: " + EXCEL_PATH);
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
		return data;
	}

	private static String getVal(Map<String, String> row, String header) {
		String v = row.get(header);
		return v != null ? v.trim() : "";
	}

	private static List<Map<String, String>> readXlsxAsMaps(String filePath) throws Exception {
		File file = new File(filePath);
		if (!file.exists()) {
			throw new IllegalStateException("Excel file not found: " + filePath);
		}

		List<String> sharedStrings = new ArrayList<>();
		List<Map<String, String>> result = new ArrayList<>();

		DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
		dbf.setNamespaceAware(false);
		DocumentBuilder db = dbf.newDocumentBuilder();

		try (ZipFile zip = new ZipFile(file)) {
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

			ZipEntry sheetEntry = zip.getEntry("xl/worksheets/sheet1.xml");
			if (sheetEntry == null) {
				throw new IllegalStateException("Worksheet sheet1.xml not found in " + filePath);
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
