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

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.denome.DenomeUtils;
import com.teleonome.framework.exception.MicrocontrollerCommunicationException;
import com.teleonome.framework.hypothalamus.Hypothalamus;
import com.teleonome.framework.microcontroller.MicroController;
import com.teleonome.framework.microcontroller.TtySerialPort;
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
 * A reading the board does not have is an empty field, and the pulse keeps the last value of an empty field, so
 * Board Reachable is the field that says the others are stale. Newer firmware may append fields: only the first
 * BOARD_FIELDS are passed on, so the token count always matches the sperm's Sensor Value Definitions (the pulse
 * drops a line whose token count differs). Add a field = add it here and a Sensor Value Definition in a new sperm.
 *
 * Config parameters (Microcontroller Config Parameter denes, deneword name = dene name), all optional:
 *   Transport            http (default; the board on WiFi) or serial (RS485 / USB, later)
 *   Board Address        192.168.4.50 (the board on the Sump's WiFi SumpTrough, reached through the Pi's second WiFi)
 *   Http Timeout Millis  5000
 *   Board Serial Port    /dev/ttyUSB0 (Transport serial)
 *   Serial Data Rate     115200 (Transport serial)
 */
public class ChinampaMicroController extends MicroController {

	public static final String DEVICE_TYPE = "ChinampaWaterSensor";
	public static final int BOARD_FIELDS = 14;
	public static final String TRANSPORT_HTTP = "http";
	public static final String TRANSPORT_SERIAL = "serial";
	private static final long SERIAL_READ_TIMEOUT_MILLIS = 500;
	private static final long SERIAL_ANSWER_TIMEOUT_MILLIS = 4000;
	private static final int MAX_LINE_LENGTH = 2000;

	private Logger logger;
	private String transport = TRANSPORT_HTTP;
	private String boardAddress = "192.168.4.50";
	private int httpTimeoutMillis = 5000;
	private String boardSerialPort = "/dev/ttyUSB0";
	private int serialDataRate = 115200;
	private TtySerialPort serialPort;
	private ChinampaReader reader;
	private ChinampaWriter writer;
	private boolean lastReachable = true;  // to log only the changes

	public ChinampaMicroController(Hypothalamus h, DenomeManager d, String n) {
		super(h, d, n);
		logger = Logger.getLogger(getClass());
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
		createReaderWriter();
		logger.info("Chinampa initialised, transport=" + transport + " board="
				+ (TRANSPORT_SERIAL.equals(transport) ? boardSerialPort : boardAddress));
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
	 * BOARD_FIELDS + 1 tokens. When the board does not answer: empty board fields and false.
	 */
	String buildSensorLine() {
		String boardLine = null;
		try {
			boardLine = TRANSPORT_SERIAL.equals(transport) ? readBoardLineSerial() : readBoardLineHttp();
		} catch (IOException e) {
			if (lastReachable) logger.warn("Chinampa board not answering (" + transport + "): " + e.getMessage());
		}
		String[] fields = boardLine == null ? null : boardFields(boardLine);
		boolean reachable = fields != null;
		if (reachable != lastReachable) logger.info("Chinampa board " + (reachable ? "answering again" : "not answering"));
		lastReachable = reachable;
		if (fields == null) {
			fields = new String[BOARD_FIELDS];
			Arrays.fill(fields, "");
		}
		return String.join("#", fields) + "#" + reachable;
	}

	/** The first BOARD_FIELDS fields of a board line, or null if it is not one. */
	static String[] boardFields(String line) {
		line = line.trim();
		if (!line.startsWith(DEVICE_TYPE + "#")) return null;
		String[] tokens = line.split("#", -1);  // -1 keeps the empty fields at the end
		if (tokens.length < BOARD_FIELDS) return null;
		return Arrays.copyOf(tokens, BOARD_FIELDS);
	}

	private String readBoardLineHttp() throws IOException {
		HttpURLConnection c = (HttpURLConnection) new URL("http://" + boardAddress + "/api/sensordata").openConnection();
		c.setConnectTimeout(httpTimeoutMillis);
		c.setReadTimeout(httpTimeoutMillis);
		c.setRequestProperty("Accept", "text/plain");
		try {
			int code = c.getResponseCode();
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
