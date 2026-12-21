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
		return o;
	}

	@Override
	public String toString() {
		return name + " (" + String.join(",", functions) + ", " + serial + ") at " + address + ":" + port + " firmware " + firmware + ", " + getState();
	}
}
