package com.teleonome.framework.network;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.teleonome.framework.utils.Utils;

/**
 * 2026-12-21 (Module-Discovery-Design.pdf, section 3): finds the DigitalStables modules on the network (water sensor
 * boards, Nitro, cameras), each announcing _digitalstables._tcp with a TXT that says what it is (proto, function,
 * serial, name, hardware, firmware, data). One instance per Hypothalamus, shared by every function: it knows nothing
 * about water or nitrogen, only who is there.
 *
 * It only listens, through avahi, which already runs on every Teleonome and keeps its own cache of what the network
 * announces: every SCAN_SECONDS it runs avahi-browse --parsable --resolve --terminate and reads the resolved IPv4
 * lines. Nothing is announced from the Pi for this and no JmDNS instance is made (JmDNS's re-announcing drained
 * Annabelle's ESP32 memory in October, Continuity bug #24). Needs the avahi-utils package (createteleonome.sh installs it).
 *
 * The registry is keyed by serial number, the module's identity: a module that changes address, host name or name
 * stays the same entry. One missing from SCANS_BEFORE_NOT_PRESENT scans in a row is Not present, never forgotten.
 * After each scan the registry is written to DiscoveredModules.json in the Teleonome's folder, for the webapp.
 *
 * Check on a Pi, without the Hypothalamus:
 *   java -cp TeleonomeHypothalamus.jar com.teleonome.framework.network.ModuleDiscovery
 */
public class ModuleDiscovery extends Thread {

	public static final String SERVICE_TYPE = "_digitalstables._tcp";
	public static final String FILE_NAME = "DiscoveredModules.json";
	public static final int SCAN_SECONDS = 60;
	public static final int SCANS_BEFORE_NOT_PRESENT = 3;
	/** The TXT versions this framework understands. */
	public static final Set<String> KNOWN_PROTOS = Collections.unmodifiableSet(new HashSet<String>(java.util.Arrays.asList("1")));
	private static final long AVAHI_TIMEOUT_SECONDS = 20;

	private static final Logger logger = Logger.getLogger(ModuleDiscovery.class);

	private final Map<String, DiscoveredModule> modules = new TreeMap<String, DiscoveredModule>();
	/** Announcements that cannot be read (no valid serial, unknown proto), by service name: listed, never read. */
	private final Map<String, JSONObject> notUnderstood = new TreeMap<String, JSONObject>();
	private final File registryFile;
	private volatile boolean running = true;
	private volatile long lastScan;
	private volatile String lastProblem = "";

	public ModuleDiscovery() {
		this(new File(Utils.getLocalDirectory() + FILE_NAME));
	}

	public ModuleDiscovery(File registryFile) {
		super("ModuleDiscovery");
		setDaemon(true);
		this.registryFile = registryFile;
	}

	private static ModuleDiscovery shared;

	/**
	 * The one ModuleDiscovery of this Hypothalamus, started the first time a reader asks for it (2026-12-21: by
	 * ChinampaMicroController). It reloads the last DiscoveredModules.json, so a module seen before a restart is still
	 * listed (Not present until a scan sees it again, which avahi's cache makes the first scan), and scans once before
	 * returning, so the first pulse already has the modules.
	 */
	public static synchronized ModuleDiscovery shared() {
		if (shared == null) {
			shared = new ModuleDiscovery();
			shared.loadRegistry();
			shared.scan();
			shared.start();
		}
		return shared;
	}

	/** Reads DiscoveredModules.json back, if there is one. */
	synchronized void loadRegistry() {
		if (registryFile == null || !registryFile.isFile()) return;
		try {
			JSONObject o = new JSONObject(new String(Files.readAllBytes(registryFile.toPath()), StandardCharsets.UTF_8));
			JSONArray a = o.optJSONArray("Modules");
			for (int i = 0; a != null && i < a.length(); i++) {
				DiscoveredModule m = DiscoveredModule.fromJSON(a.getJSONObject(i));
				modules.put(m.getSerial(), m);
			}
			logger.info("ModuleDiscovery: " + modules.size() + " module(s) known from " + registryFile);
		} catch (Exception e) {
			logger.warn("ModuleDiscovery: could not read " + registryFile + ", starting empty: " + e.getMessage());
		}
	}

	/** Writes the registry now (a reader calls it after changing a module's read state). */
	public synchronized void save() {
		writeRegistry();
	}

	@Override
	public void run() {
		while (running) {
			scan();
			try {
				Thread.sleep(SCAN_SECONDS * 1000L);
			} catch (InterruptedException e) {
				return;
			}
		}
	}

	public void shutdown() {
		running = false;
		interrupt();
	}

	/** One scan: ask avahi, update the registry, write the file. Safe to call from any thread. */
	public synchronized void scan() {
		long now = System.currentTimeMillis();
		List<String> lines;
		try {
			lines = runAvahiBrowse();
		} catch (Exception e) {
			// avahi missing or stuck: the registry stays as it was, nothing is marked missing for it
			String problem = e.getMessage() == null ? e.toString() : e.getMessage();
			if (!problem.equals(lastProblem)) logger.warn("ModuleDiscovery: could not ask avahi: " + problem);
			lastProblem = problem;
			return;
		}
		if (!lastProblem.isEmpty()) logger.info("ModuleDiscovery: avahi answers again");
		lastProblem = "";
		apply(parse(lines), now);
		lastScan = now;
		writeRegistry();
	}

	/** Updates the registry with one scan's announcements (serial -> what was announced). */
	synchronized void apply(Map<String, Announcement> seen, long now) {
		for (Announcement a : seen.values()) {
			DiscoveredModule m = modules.get(a.serial);
			if (m == null) {
				m = new DiscoveredModule(a.serial);
				modules.put(a.serial, m);
				m.update(a.host, a.address, a.port, a.txt, now);
				logger.info("ModuleDiscovery: found " + m);
			} else {
				boolean wasPresent = m.isPresent();
				String before = m.getAddress() + "|" + m.getName() + "|" + m.getFirmware();
				m.update(a.host, a.address, a.port, a.txt, now);
				if (!wasPresent) logger.info("ModuleDiscovery: back " + m);
				else if (!before.equals(m.getAddress() + "|" + m.getName() + "|" + m.getFirmware())) logger.info("ModuleDiscovery: changed " + m);
			}
		}
		for (DiscoveredModule m : modules.values()) {
			if (seen.containsKey(m.getSerial())) continue;
			boolean wasPresent = m.isPresent();
			m.missedScan();
			if (wasPresent && !m.isPresent()) logger.info("ModuleDiscovery: not present " + m);
		}
	}

	/** Every module ever seen, present or not. */
	public synchronized List<DiscoveredModule> getModules() {
		return new ArrayList<DiscoveredModule>(modules.values());
	}

	/** The present modules that announce this function, e.g. ChinampaWaterSensor. */
	public synchronized List<DiscoveredModule> getPresentModules(String function) {
		List<DiscoveredModule> l = new ArrayList<DiscoveredModule>();
		for (DiscoveredModule m : modules.values()) {
			if (m.isPresent() && m.hasFunction(function)) l.add(m);
		}
		return l;
	}

	public synchronized DiscoveredModule getModule(String serial) {
		return serial == null ? null : modules.get(serial.trim().toLowerCase());
	}

	public long getLastScan() {
		return lastScan;
	}

	public synchronized JSONObject toJSON() {
		JSONObject o = new JSONObject();
		o.put("Service Type", SERVICE_TYPE);
		o.put("Last Scan", lastScan);
		o.put("Problem", lastProblem);
		JSONArray a = new JSONArray();
		for (DiscoveredModule m : modules.values()) a.put(m.toJSON());
		o.put("Modules", a);
		JSONArray n = new JSONArray();
		for (JSONObject j : notUnderstood.values()) n.put(j);
		o.put("Not Understood", n);
		return o;
	}

	private synchronized void writeRegistry() {
		if (registryFile == null) return;
		try {
			File tmp = new File(registryFile.getAbsolutePath() + ".tmp");
			Files.write(tmp.toPath(), toJSON().toString(2).getBytes(StandardCharsets.UTF_8));
			Files.move(tmp.toPath(), registryFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (Exception e) {
			logger.warn("ModuleDiscovery: could not write " + registryFile + ": " + e.getMessage());
		}
	}

	// ------------------------------------------------------------------------------------------------------------
	// avahi

	private List<String> runAvahiBrowse() throws IOException, InterruptedException {
		// --no-db-lookup keeps the raw service type; --terminate: what avahi has now, then exit
		ProcessBuilder pb = new ProcessBuilder("avahi-browse", "--parsable", "--resolve", "--terminate", "--no-db-lookup", SERVICE_TYPE);
		pb.redirectErrorStream(true);
		Process p;
		try {
			p = pb.start();
		} catch (IOException e) {
			throw new IOException("avahi-browse is not installed (sudo apt-get install -y avahi-utils)");
		}
		List<String> lines = new ArrayList<String>();
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = r.readLine()) != null) lines.add(line);
		}
		if (!p.waitFor(AVAHI_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
			p.destroyForcibly();
			throw new IOException("avahi-browse did not finish in " + AVAHI_TIMEOUT_SECONDS + " s");
		}
		if (p.exitValue() != 0) {
			throw new IOException("avahi-browse exited " + p.exitValue() + (lines.isEmpty() ? "" : ": " + lines.get(lines.size() - 1)));
		}
		return lines;
	}

	/** What one resolved announcement says. */
	static class Announcement {
		String serviceName, host, address, serial;
		int port;
		Map<String, String> txt = new LinkedHashMap<String, String>();
	}

	/**
	 * The resolved IPv4 lines of avahi-browse --parsable, one per module: a module seen on two interfaces is one entry.
	 *   =;wlan0;IPv4;ChinH2O;_digitalstables._tcp;local;ChinH2O.local;192.168.1.113;80;"proto=1" "function=..." ...
	 * Announcements that cannot be read go to notUnderstood.
	 */
	synchronized Map<String, Announcement> parse(Collection<String> lines) {
		Map<String, Announcement> seen = new LinkedHashMap<String, Announcement>();
		notUnderstood.clear();
		for (String line : lines) {
			if (!line.startsWith("=;")) continue;
			String[] f = line.split(";", 10);
			if (f.length < 10 || !"IPv4".equals(f[2])) continue;
			Announcement a = new Announcement();
			a.serviceName = unescape(f[3]);
			a.host = unescape(f[6]);
			a.address = f[7];
			try {
				a.port = Integer.parseInt(f[8]);
			} catch (NumberFormatException e) {
				a.port = 80;
			}
			a.txt = parseTxt(f[9]);
			String serial = a.txt.containsKey("serial") ? a.txt.get("serial").trim().toLowerCase() : "";
			String proto = a.txt.containsKey("proto") ? a.txt.get("proto").trim() : "";
			if (!serial.matches("[0-9a-f]{12}") || !KNOWN_PROTOS.contains(proto)) {
				JSONObject n = new JSONObject();
				n.put("Service Name", a.serviceName);
				n.put("Host", a.host);
				n.put("Address", a.address);
				n.put("Why", !serial.matches("[0-9a-f]{12}") ? "no valid serial in its TXT" : "unknown proto " + proto);
				notUnderstood.put(a.serviceName + "@" + a.address, n);
				continue;
			}
			a.serial = serial;
			Announcement first = seen.get(serial);
			if (first == null) {
				seen.put(serial, a);
			} else {
				// the same module on another interface: keep the first, adding any key only this one has
				for (Map.Entry<String, String> e : a.txt.entrySet()) first.txt.putIfAbsent(e.getKey(), e.getValue());
			}
		}
		return seen;
	}

	/** avahi's escapes in parsable fields: \DDD (decimal) for a byte, \c for c. */
	static String unescape(String s) {
		StringBuilder b = new StringBuilder();
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '\\' && i + 1 < s.length()) {
				if (i + 3 < s.length() && Character.isDigit(s.charAt(i + 1)) && Character.isDigit(s.charAt(i + 2)) && Character.isDigit(s.charAt(i + 3))) {
					b.append((char) Integer.parseInt(s.substring(i + 1, i + 4)));
					i += 3;
				} else {
					b.append(s.charAt(++i));
				}
			} else {
				b.append(c);
			}
		}
		return b.toString();
	}

	/** "proto=1" "function=ChinampaWaterSensor" ...: quoted key=value strings, a backslash escaping the next character. */
	static Map<String, String> parseTxt(String field) {
		Map<String, String> txt = new LinkedHashMap<String, String>();
		int i = 0;
		while (i < field.length()) {
			int open = field.indexOf('"', i);
			if (open < 0) break;
			StringBuilder item = new StringBuilder();
			int j = open + 1;
			for (; j < field.length(); j++) {
				char c = field.charAt(j);
				if (c == '\\' && j + 1 < field.length()) {
					item.append(c).append(field.charAt(++j));
				} else if (c == '"') {
					break;
				} else {
					item.append(c);
				}
			}
			String s = unescape(item.toString());
			int eq = s.indexOf('=');
			if (eq > 0) txt.put(s.substring(0, eq).trim().toLowerCase(), s.substring(eq + 1));
			else if (!s.isEmpty()) txt.put(s.trim().toLowerCase(), "");
			i = j + 1;
		}
		return txt;
	}

	// ------------------------------------------------------------------------------------------------------------

	/** One scan, printed: the check on a Pi (and nothing is written unless --write is given). */
	public static void main(String[] args) throws Exception {
		boolean write = args.length > 0 && args[0].equals("--write");
		ModuleDiscovery d = new ModuleDiscovery(write ? new File(Utils.getLocalDirectory() + FILE_NAME) : null);
		d.scan();
		JSONObject o = d.toJSON();
		if (!o.getString("Problem").isEmpty()) {
			System.out.println("Could not ask avahi: " + o.getString("Problem"));
			System.exit(1);
		}
		List<DiscoveredModule> all = d.getModules();
		System.out.println(all.size() + " module(s) announcing " + SERVICE_TYPE + ":");
		for (DiscoveredModule m : all) System.out.println("  " + m);
		JSONArray n = o.getJSONArray("Not Understood");
		for (int i = 0; i < n.length(); i++) System.out.println("  not understood: " + n.getJSONObject(i));
		if (write) System.out.println("written to " + Utils.getLocalDirectory() + FILE_NAME);
	}
}
