package com.teleonome.framework.network;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 2026-12-21 (Module-Discovery-Design.pdf, section 3): one DigitalStables module seen on the network, announcing
 * _digitalstables._tcp. Its serial number (the ESP32's efuse MAC) is its identity: the address, host name and name may
 * change and it stays the same module. Kept by ModuleDiscovery.
 */
public class DiscoveredModule {

	/** Seen in the last scan. */
	public static final String PRESENT = "Present";
	/** Seen before, missing from ModuleDiscovery.SCANS_BEFORE_NOT_PRESENT scans in a row. */
	public static final String NOT_PRESENT = "Not present";

	// What the reader of its function last found (Module-Discovery-Design.pdf, section 5); empty until it is read
	public static final String READ_READING = "Reading";
	public static final String READ_WRONG_SECRET = "Wrong secret";
	public static final String READ_NOT_ANSWERING = "Not answering";

	private final String serial;
	private List<String> functions = new ArrayList<String>();
	private String name = "";
	private String host = "";
	private String address = "";
	private int port;
	private String proto = "";
	private String hardware = "";
	private String firmware = "";
	private String dataPath = "";
	private Map<String, String> txt = new LinkedHashMap<String, String>();
	private long firstSeen;
	private long lastSeen;
	private int missedScans;
	private String readState = "";
	private long readStateSince;
	private long lastRead;

	public DiscoveredModule(String serial) {
		this.serial = serial;
	}

	/** Takes what one resolved announcement says (the identity, serial, does not change). */
	void update(String host, String address, int port, Map<String, String> txt, long now) {
		this.host = host;
		this.address = address;
		this.port = port;
		this.txt = new LinkedHashMap<String, String>(txt);
		this.proto = value(txt, "proto");
		this.name = value(txt, "name");
		this.hardware = value(txt, "hardware");
		this.firmware = value(txt, "firmware");
		this.dataPath = value(txt, "data");
		List<String> f = new ArrayList<String>();
		for (String s : value(txt, "function").split(",")) {
			if (!s.trim().isEmpty()) f.add(s.trim());
		}
		this.functions = f;
		if (firstSeen == 0) firstSeen = now;
		lastSeen = now;
		missedScans = 0;
	}

	private static String value(Map<String, String> txt, String key) {
		String v = txt.get(key);
		return v == null ? "" : v.trim();
	}

	/** Set by the reader of its function after each attempt; returns true when the state changed (to log once). */
	public synchronized boolean setReadState(String state, long now) {
		if (READ_READING.equals(state)) lastRead = now;
		if (state.equals(readState)) return false;
		readState = state;
		readStateSince = now;
		return true;
	}

	public String getReadState() { return readState; }
	public long getReadStateSince() { return readStateSince; }
	public long getLastRead() { return lastRead; }

	/** Back from DiscoveredModules.json after a restart: what it was, Not present until a scan sees it again. */
	static DiscoveredModule fromJSON(JSONObject o) {
		DiscoveredModule m = new DiscoveredModule(o.getString("Serial"));
		JSONArray f = o.optJSONArray("Functions");
		for (int i = 0; f != null && i < f.length(); i++) m.functions.add(f.getString(i));
		m.name = o.optString("Name", "");
		m.host = o.optString("Host", "");
		m.address = o.optString("Address", "");
		m.port = o.optInt("Port", 80);
		m.proto = o.optString("Proto", "");
		m.hardware = o.optString("Hardware", "");
		m.firmware = o.optString("Firmware", "");
		m.dataPath = o.optString("Data Path", "");
		m.firstSeen = o.optLong("First Seen", 0);
		m.lastSeen = o.optLong("Last Seen", 0);
		m.lastRead = o.optLong("Last Read", 0);
		m.missedScans = ModuleDiscovery.SCANS_BEFORE_NOT_PRESENT;
		return m;
	}

	void missedScan() {
		missedScans++;
	}

	public String getSerial() { return serial; }
	public List<String> getFunctions() { return Collections.unmodifiableList(functions); }
	public boolean hasFunction(String function) { return functions.contains(function); }
	public String getName() { return name; }
	public String getHost() { return host; }
	public String getAddress() { return address; }
	public int getPort() { return port; }
	public String getProto() { return proto; }
	public String getHardware() { return hardware; }
	public String getFirmware() { return firmware; }
	/** Where its readings are (e.g. /api/sensordata); empty for a module that sends by itself (a camera). */
	public String getDataPath() { return dataPath; }
	public Map<String, String> getTxt() { return Collections.unmodifiableMap(txt); }
	public long getFirstSeen() { return firstSeen; }
	public long getLastSeen() { return lastSeen; }
	public int getMissedScans() { return missedScans; }
	public String getState() { return missedScans >= ModuleDiscovery.SCANS_BEFORE_NOT_PRESENT ? NOT_PRESENT : PRESENT; }
	public boolean isPresent() { return PRESENT.equals(getState()); }

	/** http://address:port, the base of every request to it. */
	public String getBaseUrl() {
		return "http://" + address + (port == 80 || port == 0 ? "" : ":" + port);
	}

	public JSONObject toJSON() {
		JSONObject o = new JSONObject();
		o.put("Serial", serial);
		o.put("Functions", new JSONArray(functions));
		o.put("Name", name);
		o.put("Host", host);
		o.put("Address", address);
		o.put("Port", port);
		o.put("Proto", proto);
		o.put("Hardware", hardware);
		o.put("Firmware", firmware);
		o.put("Data Path", dataPath);
		o.put("First Seen", firstSeen);
		o.put("Last Seen", lastSeen);
		o.put("Missed Scans", missedScans);
		o.put("State", getState());
		o.put("Read State", readState);
		o.put("Read State Since", readStateSince);
		o.put("Last Read", lastRead);
		return o;
	}

	@Override
	public String toString() {
		return name + " (" + String.join(",", functions) + ", " + serial + ") at " + address + ":" + port + " firmware " + firmware + ", " + getState();
	}
}
