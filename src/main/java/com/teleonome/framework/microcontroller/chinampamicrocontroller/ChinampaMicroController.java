package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.denome.DenomeUtils;
import com.teleonome.framework.denome.Identity;
import com.teleonome.framework.exception.MicrocontrollerCommunicationException;
import com.teleonome.framework.hypothalamus.Hypothalamus;
import com.teleonome.framework.microcontroller.MicroController;
import com.teleonome.framework.microcontroller.TtySerialPort;
import com.teleonome.framework.network.DiscoveredModule;
import com.teleonome.framework.network.ModuleDiscovery;
import com.teleonome.framework.security.totp.TOTP;
import com.teleonome.framework.utils.Utils;

// com.teleonome.framework.microcontroller.chinampamicrocontroller.ChinampaMicroController
/**
 * Chinampa (2026-12-18): reads the ChinampaWaterSensor board (ChinampaSensorBoard, firmware 8+) for the Chinampa
 * Teleonome. Not the mother: the mother stays the Egg's SimpleMicroController (the customer's secret in the file
 * SecretKey) until the board is wired to the Pi by RS485 (the Meninges shield); then a new sperm changes the mother
 * and this microcontroller's Transport.
 *
 * The board answers GetSensorData with one '#' line, the same on its serial port and at GET /api/sensordata.
 * Positions are fixed - append only, never renumber (they are the Sensor Request Queue Positions, 1-based, in the
 * Chinampa sperm):
 *   1 Device Type (ChinampaWaterSensor)   2 Serial Number          3 Board UTC (Unix seconds)   4 Firmware
 *   5 pH                                  6 pH mV                  7 Water Temperature C        8 Tank Level cm
 *   9 DO mg/L                             10 DO % Saturation       11 Board Temperature C       12 WiFi RSSI dBm
 *   13 Board IP Address                   14 Board Uptime s
 * and this class adds
 *   15 Board Reachable (true / false)
 * and, once ChinampaFish.sperm is in the Denome (its Sensor Value Definitions ask for them),
 *   16 pH Status   17 Water Temperature Status   18 Dissolved Oxygen Status   19 DO Saturation Status
 * green / yellow / red / grey for the chosen fish (ChinampaFishStatus). Without the sperm they are not sent, so this
 * version works before and after it is fertilized.
 * A reading the board does not have is an empty field, and the pulse keeps the last value of an empty field, so
 * Board Reachable is the field that says the others are stale. Newer firmware may append fields: only the first
 * BOARD_FIELDS are passed on, so the token count always matches the sperm's Sensor Value Definitions (the pulse
 * drops a line whose token count differs). Add a field = add it here and a Sensor Value Definition in a new sperm.
 *
 * Finding the boards (2026-12-21, Module-Discovery-Design.pdf): with Transport http, the boards are found by
 * ModuleDiscovery (every module announcing _digitalstables._tcp with function=ChinampaWaterSensor), however many there
 * are, and each pulse every one present is read (with a code from the customer's secret in SecretKey) and becomes a
 * telepathon (ChinampaWaterSensorDeserializer, ChinampaTelepathonIntake), named after the board. One of them, the
 * primary, also gives the pulse's line above, which Chinampa's own logic uses: the one whose serial is Primary Board
 * Serial, else the one first seen (still the same one after a restart: ModuleDiscovery keeps them in
 * DiscoveredModules.json). Board Address is only the fallback for when discovery finds no board (no avahi-browse,
 * or firmware before 13). Having this microcontroller in the Denome is what says "this Teleonome reads
 * ChinampaWaterSensor boards"; a Nitro will come with its own.
 *
 * Config parameters (Microcontroller Config Parameter denes, deneword name = dene name), all optional:
 *   Transport            http (default; the board on WiFi) or serial (RS485 / USB, later)
 *   Primary Board Serial the serial number of the board that gives the pulse's line (default: the first one seen)
 *   Board Address        ChinH2O.local (only when discovery finds no board)
 *   Http Timeout Millis  5000
 *   Board Serial Port    /dev/ttyUSB0 (Transport serial)
 *   Serial Data Rate     115200 (Transport serial)
 */
public class ChinampaMicroController extends MicroController {

	public static final String DEVICE_TYPE = "ChinampaWaterSensor";
	public static final int BOARD_FIELDS = 14;
	/** The readings that get a status, positions 16-19 in this order (append only), and their fields in the board's line. */
	private static final String[] STATUS_READINGS = { "pH", "Water Temperature", "Dissolved Oxygen", "DO Saturation" };
	private static final int[] STATUS_FIELDS = { 4, 6, 8, 9 };
	public static final String TRANSPORT_HTTP = "http";
	public static final String TRANSPORT_SERIAL = "serial";
	private static final long SERIAL_READ_TIMEOUT_MILLIS = 500;
	private static final long SERIAL_ANSWER_TIMEOUT_MILLIS = 4000;
	private static final int MAX_LINE_LENGTH = 2000;

	private Logger logger;
	private String transport = TRANSPORT_HTTP;
	private String boardAddress = "ChinH2O.local";
	private int httpTimeoutMillis = 5000;
	private String boardSerialPort = "/dev/ttyUSB0";
	private int serialDataRate = 115200;
	private TtySerialPort serialPort;
	private ChinampaReader reader;
	private ChinampaWriter writer;
	private boolean lastReachable = true;  // to log only the changes
	private String primaryBoardSerial = "";
	private ModuleDiscovery discovery;
	private ChinampaTelepathonIntake telepathonIntake;
	private ChinampaWaterSensorDeserializer deserializer;
	private String lastPrimary = "";  // to log only the changes
	private boolean lastUsedFallback = false;
	private ChinampaFishStatus fishStatus;

	public ChinampaMicroController(Hypothalamus h, DenomeManager d, String n) {
		super(h, d, n);
		logger = Logger.getLogger(getClass());
		fishStatus = new ChinampaFishStatus((chain, dene, word) -> aDenomeManager.getDeneWordAttributeByIdentity(
				new Identity(aDenomeManager.getDenomeName(), TeleonomeConstants.NUCLEI_PURPOSE, chain, dene, word),
				TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE), logger);
	}

	@Override
	public void init(JSONArray configParams) throws MicrocontrollerCommunicationException {
		for (int i = 0; configParams != null && i < configParams.length(); i++) {
			try {
				JSONObject configDene = configParams.getJSONObject(i);
				String name = configDene.getString("Name");
				Object value = DenomeUtils.getDeneWordAttributeByDeneWordNameFromDene(configDene, name, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
				if (value == null) continue;
				String v = value.toString().trim();
				switch (name) {
					case "Transport": transport = v.toLowerCase(); break;
					case "Board Address": boardAddress = v; break;
					case "Primary Board Serial": primaryBoardSerial = v.toLowerCase(); break;
					case "Http Timeout Millis": httpTimeoutMillis = Integer.parseInt(v); break;
					case "Board Serial Port": boardSerialPort = v; break;
					case "Serial Data Rate": serialDataRate = Integer.parseInt(v); break;
					default: break;
				}
			} catch (JSONException | NumberFormatException e) {
				logger.warn(Utils.getStringException(e));
			}
		}
		if (!TRANSPORT_HTTP.equals(transport) && !TRANSPORT_SERIAL.equals(transport)) {
			logger.warn("Unknown Transport '" + transport + "', using http");
			transport = TRANSPORT_HTTP;
		}
		if (TRANSPORT_SERIAL.equals(transport)) {
			serialPort = new TtySerialPort(boardSerialPort, serialDataRate, SERIAL_READ_TIMEOUT_MILLIS);
			// not fatal: readBoardLine() reopens the port when the board is back
			if (!serialPort.openPort()) logger.warn("Could not open the Chinampa board on " + boardSerialPort);
		}
		if (TRANSPORT_HTTP.equals(transport)) {
			telepathonIntake = new ChinampaTelepathonIntake(aDenomeManager, hypothalamus, logger);
			deserializer = new ChinampaWaterSensorDeserializer(aDenomeManager.getMnemosyneManager());
			discovery = ModuleDiscovery.shared();
		}
		createReaderWriter();
		logger.info("Chinampa initialised, transport=" + transport + " board="
				+ (TRANSPORT_SERIAL.equals(transport) ? boardSerialPort
						: discovery.getPresentModules(DEVICE_TYPE).size() + " found by discovery, fallback " + boardAddress));
	}

	private void createReaderWriter() {
		reader = new ChinampaReader(new StringReader(""), this);
		writer = new ChinampaWriter(new StringWriter(), reader);
	}

	@Override
	public BufferedWriter getWriter() throws IOException {
		createReaderWriter();
		return writer;
	}

	@Override
	public BufferedReader getReader() throws IOException {
		return reader;
	}

	@Override
	public void reconnect() throws IOException {
		if (serialPort != null) {
			serialPort.closePort();
			if (!serialPort.openPort()) throw new IOException("Could not open the Chinampa board on " + boardSerialPort);
		}
		createReaderWriter();
	}

	/**
	 * The pulse's GetSensorData answer: the board's first BOARD_FIELDS fields plus Board Reachable, always
	 * BOARD_FIELDS + 1 tokens, then the fish statuses if the Denome asks for them. When the board does not answer:
	 * empty board fields and false.
	 */
	String buildSensorLine() {
		String boardLine = null;
		if (TRANSPORT_HTTP.equals(transport)) {
			boardLine = readDiscoveredBoards();
		} else {
			try {
				boardLine = readBoardLineSerial();
			} catch (IOException e) {
				if (lastReachable) logger.warn("Chinampa board not answering (" + transport + "): " + e.getMessage());
			}
		}
		String[] fields = boardLine == null ? null : boardFields(boardLine);
		boolean reachable = fields != null;
		if (reachable != lastReachable) logger.info("Chinampa board " + (reachable ? "answering again" : "not answering"));
		lastReachable = reachable;
		if (fields == null) {
			fields = new String[BOARD_FIELDS];
			Arrays.fill(fields, "");
		}
		String sensorLine = String.join("#", fields) + "#" + reachable;
		if (!wantsFishStatus()) return sensorLine;
		String[] values = new String[STATUS_READINGS.length];
		for (int i = 0; i < values.length; i++) values[i] = fields[STATUS_FIELDS[i]];
		return sensorLine + "#" + String.join("#", fishStatus.statuses(STATUS_READINGS, values, System.currentTimeMillis()));
	}

	/** True once ChinampaFish.sperm's Sensor Value Definitions are in the Denome: the pulse drops a line with other than the number of tokens it expects. */
	private boolean wantsFishStatus() {
		List<?> expected = aDenomeManager.getSensorsDeneWordsBySensorRequestQueuePositionByMicroControllerPointer(
				"@" + aDenomeManager.getDenomeName() + ":" + TeleonomeConstants.NUCLEI_INTERNAL + ":" + TeleonomeConstants.DENECHAIN_COMPONENTS + ":" + getName());
		return expected != null && expected.size() == BOARD_FIELDS + 1 + STATUS_READINGS.length;
	}

	/** The first BOARD_FIELDS fields of a board line, or null if it is not one. */
	static String[] boardFields(String line) {
		line = line.trim();
		if (!line.startsWith(DEVICE_TYPE + "#")) return null;
		String[] tokens = line.split("#", -1);  // -1 keeps the empty fields at the end
		if (tokens.length < BOARD_FIELDS) return null;
		return Arrays.copyOf(tokens, BOARD_FIELDS);
	}

	/**
	 * Reads every board discovery has found and makes each a telepathon; returns the primary's line (null if it did
	 * not answer). Without any board found, reads Board Address as before (no telepathon then: its serial is unknown).
	 */
	private String readDiscoveredBoards() {
		List<DiscoveredModule> boards = discovery.getPresentModules(DEVICE_TYPE);
		if (boards.isEmpty()) {
			if (!lastUsedFallback) logger.info("Chinampa: discovery finds no " + DEVICE_TYPE + ", reading Board Address " + boardAddress);
			lastUsedFallback = true;
			try {
				return readBoardLineHttp("http://" + boardAddress + "/api/sensordata");
			} catch (IOException e) {
				if (lastReachable) logger.warn("Chinampa board not answering at " + boardAddress + ": " + e.getMessage());
				return null;
			}
		}
		if (lastUsedFallback) logger.info("Chinampa: discovery finds " + boards.size() + " " + DEVICE_TYPE + ", no longer reading Board Address");
		lastUsedFallback = false;

		DiscoveredModule primary = choosePrimary(boards);
		if (!primary.getSerial().equals(lastPrimary)) {
			logger.info("Chinampa: primary board (the pulse's line) is " + primary);
			lastPrimary = primary.getSerial();
		}
		String code = currentCode();
		String primaryLine = null;
		boolean changed = false;
		for (DiscoveredModule board : boards) {
			String line = null;
			String state;
			long now = System.currentTimeMillis();
			try {
				String path = board.getDataPath().isEmpty() ? "/api/sensordata" : board.getDataPath();
				line = readBoardLineHttp(board.getBaseUrl() + path + (code == null ? "" : "?code=" + code));
				state = boardFields(line) == null ? DiscoveredModule.READ_NOT_ANSWERING : DiscoveredModule.READ_READING;
			} catch (UnauthorizedException e) {
				state = DiscoveredModule.READ_WRONG_SECRET;
			} catch (IOException e) {
				state = DiscoveredModule.READ_NOT_ANSWERING;
			}
			if (board.setReadState(state, now)) {
				changed = true;
				logger.info("Chinampa: " + board.getName() + " (" + board.getSerial() + ") " + state
						+ (DiscoveredModule.READ_WRONG_SECRET.equals(state) ? ": it has another customer's secret, or none (Allocate Customer)" : ""));
			}
			if (!DiscoveredModule.READ_READING.equals(state)) continue;
			if (board == primary) primaryLine = line;
			try {
				JSONObject telepathon = deserializer.deserialise(aDenomeManager.getDenomeName(), line, board);
				if (telepathon != null) telepathonIntake.accept(telepathon, deserializer.getSourceoriginaltime(), line);
			} catch (Exception e) {
				logger.warn("Chinampa: could not take " + board.getName() + "'s reading: " + Utils.getStringException(e));
			}
		}
		if (changed) discovery.save();
		return primaryLine;
	}

	/** Primary Board Serial if it is present, else the board first seen (then the lowest serial). */
	private DiscoveredModule choosePrimary(List<DiscoveredModule> boards) {
		DiscoveredModule best = null;
		for (DiscoveredModule b : boards) {
			if (b.getSerial().equals(primaryBoardSerial)) return b;
			if (best == null || b.getFirstSeen() < best.getFirstSeen()
					|| (b.getFirstSeen() == best.getFirstSeen() && b.getSerial().compareTo(best.getSerial()) < 0)) best = b;
		}
		return best;
	}

	/** The current code from the customer's secret (SecretKey, read each pulse: Allocate Teleonome needs no restart). */
	private String currentCode() {
		try {
			String secret = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(Utils.getLocalDirectory() + "SecretKey")), StandardCharsets.UTF_8).trim();
			if (secret.isEmpty()) return null;
			return new TOTP().generateCurrentNumberFromBase32(secret);
		} catch (Exception e) {
			logger.debug("Chinampa: no code (SecretKey): " + e.getMessage());
			return null;
		}
	}

	/** HTTP 401: the board wants a code from another secret. */
	static class UnauthorizedException extends IOException {
		private static final long serialVersionUID = 1L;
		UnauthorizedException() { super("HTTP 401"); }
	}

	private String readBoardLineHttp(String url) throws IOException {
		HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
		c.setConnectTimeout(httpTimeoutMillis);
		c.setReadTimeout(httpTimeoutMillis);
		c.setRequestProperty("Accept", "text/plain");
		try {
			int code = c.getResponseCode();
			if (code == 401) throw new UnauthorizedException();
			if (code != 200) throw new IOException("HTTP " + code);
			try (InputStream in = c.getInputStream()) {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				byte[] buf = new byte[512];
				int n;
				while ((n = in.read(buf)) > 0 && out.size() < MAX_LINE_LENGTH) out.write(buf, 0, n);
				return out.toString(StandardCharsets.UTF_8.name()).trim();
			}
		} finally {
			c.disconnect();
		}
	}

	/** Sends GetSensorData (no line ending: the board takes a 150 ms pause as the end) and waits for the line. */
	private synchronized String readBoardLineSerial() throws IOException {
		if (!serialPort.isOpen() && !serialPort.openPort()) throw new IOException("cannot open " + boardSerialPort);
		InputStream in = serialPort.getInputStream();
		OutputStream out = serialPort.getOutputStream();
		while (in.available() > 0) in.read();  // whatever the board printed since the last pulse
		out.write("GetSensorData".getBytes(StandardCharsets.US_ASCII));
		out.flush();
		BufferedReader lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
		long deadline = System.currentTimeMillis() + SERIAL_ANSWER_TIMEOUT_MILLIS;
		while (System.currentTimeMillis() < deadline) {
			String line;
			try {
				line = lines.readLine();
			} catch (TtySerialPort.SerialTimeoutException e) {
				continue;
			}
			if (line == null) break;
			if (line.trim().startsWith(DEVICE_TYPE + "#")) return line.trim();
			logger.debug("Chinampa board said: " + line);
		}
		throw new IOException("no GetSensorData line within " + SERIAL_ANSWER_TIMEOUT_MILLIS + " ms");
	}
}
