package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeUtils;
import com.teleonome.framework.denome.Identity;
import com.teleonome.framework.mnemosyne.MnemosyneManager;
import com.teleonome.framework.network.DiscoveredModule;
import com.teleonome.framework.utils.Utils;

/**
 * 2026-12-21 (Module-Discovery-Design.pdf, section 4): one ChinampaWaterSensor board's /api/sensordata line, as its
 * telepathon DeneChain in the Telepathons nucleus, named after the board (field 14, else the name it announces).
 * Chinampa's own: nothing from Annabelle's deserializers is used.
 *
 * The line (ChinampaMicroController's class comment has the full list), 0-based:
 *   0 ChinampaWaterSensor  1 serial  2 board UTC  3 firmware  4 pH  5 pH mV  6 water C  7 tank cm  8 DO mg/L
 *   9 DO %  10 board C  11 RSSI  12 IP  13 uptime s  14 name (firmware 13+)
 * An empty field (a reading the board does not have) is left out of the chain.
 */
public class ChinampaWaterSensorDeserializer {

	private static final Logger logger = Logger.getLogger(ChinampaWaterSensorDeserializer.class);
	/** A board clock further than this from the Pi's is not trusted: the Pi's time is used and Invalid Time is set. */
	private static final long MAX_CLOCK_DIFFERENCE_SECONDS = 3 * 60;

	private final MnemosyneManager mnemosyneManager;
	private long sourceoriginaltime;

	public ChinampaWaterSensorDeserializer(MnemosyneManager mnemosyneManager) {
		this.mnemosyneManager = mnemosyneManager;
	}

	/** The time of the last chain made (seconds). */
	public long getSourceoriginaltime() {
		return sourceoriginaltime;
	}

	/** The telepathon for this line, or null if the line is not a ChinampaWaterSensor line from this module. */
	public JSONObject deserialise(String teleonomeName, String line, DiscoveredModule module) {
		String[] t = line.trim().split("#", -1);
		if (t.length < ChinampaMicroController.BOARD_FIELDS || !ChinampaMicroController.DEVICE_TYPE.equals(t[0])) {
			logger.warn("ChinampaWaterSensorDeserializer: not a board line from " + module.getName() + ": " + line);
			return null;
		}
		String serial = t[1].trim().toLowerCase();
		if (!serial.equals(module.getSerial())) {
			// the address now belongs to another board (DHCP gave it away): the next scan sorts it out
			logger.warn("ChinampaWaterSensorDeserializer: " + module.getAddress() + " answered with serial " + serial + ", expected " + module.getSerial());
			return null;
		}
		String name = t.length > 14 && !t[14].trim().isEmpty() ? t[14].trim() : module.getName();
		if (name.isEmpty()) name = ChinampaMicroController.DEVICE_TYPE + " " + serial;
		name = name.replace(":", "-");  // ':' separates the parts of an Identity

		long now = System.currentTimeMillis() / 1000;
		long boardTime = parseLong(t[2]);
		boolean timeCorrected = boardTime <= 0 || Math.abs(boardTime - now) > MAX_CLOCK_DIFFERENCE_SECONDS;
		long secondsTime = timeCorrected ? now : boardTime;
		sourceoriginaltime = secondsTime;

		JSONObject chain = new JSONObject();
		chain.put("Name", name);
		chain.put("Serial Number", serial);
		chain.put("Raw Data", line.trim());
		chain.put("Seconds Time", secondsTime);
		JSONArray denes = new JSONArray();
		chain.put("Denes", denes);

		JSONArray conf = dene(denes, TeleonomeConstants.TELEPATHON_DENE_CONFIGURATION);
		conf.put(word("Device Type Id", ChinampaMicroController.DEVICE_TYPE, null, TeleonomeConstants.DATATYPE_STRING));
		conf.put(word("Serial Number", serial, null, TeleonomeConstants.DATATYPE_STRING));
		conf.put(word("Firmware", t[3].trim(), null, TeleonomeConstants.DATATYPE_STRING));
		if (!module.getHardware().isEmpty()) conf.put(word("Hardware", module.getHardware(), null, TeleonomeConstants.DATATYPE_STRING));
		conf.put(word("Board Host", module.getHost(), null, TeleonomeConstants.DATATYPE_STRING));

		dene(denes, TeleonomeConstants.TELEPATHON_DENE_SENSORS);

		JSONArray p = dene(denes, TeleonomeConstants.TELEPATHON_DENE_PURPOSE);
		p.put(word("Seconds Time", "" + secondsTime, null, TeleonomeConstants.DATATYPE_LONG));
		p.put(word("Local Time", Utils.epochToLocalTimeString(secondsTime), null, TeleonomeConstants.DATATYPE_STRING));
		if (timeCorrected) {
			p.put(word("Invalid Time", "true", null, TeleonomeConstants.DATATYPE_BOOLEAN));
			p.put(word("Board Time", "" + boardTime, null, TeleonomeConstants.DATATYPE_LONG));
		}
		long millis = secondsTime * 1000;
		number(p, teleonomeName, name, millis, "pH", t[4], null, true);
		number(p, teleonomeName, name, millis, "pH mV", t[5], "mV", false);
		number(p, teleonomeName, name, millis, "Water Temperature", t[6], "C", true);
		number(p, teleonomeName, name, millis, "Tank Level", t[7], "cm", true);
		number(p, teleonomeName, name, millis, "Dissolved Oxygen", t[8], "mg/L", true);
		number(p, teleonomeName, name, millis, "DO Saturation", t[9], "%", true);
		number(p, teleonomeName, name, millis, "Board Temperature", t[10], "C", false);
		number(p, teleonomeName, name, millis, "WiFi RSSI", t[11], "dBm", true);
		if (!t[12].trim().isEmpty()) p.put(word("IP Address", t[12].trim(), null, TeleonomeConstants.DATATYPE_STRING));
		number(p, teleonomeName, name, millis, "Uptime", t[13], "s", false);
		return chain;
	}

	private static JSONArray dene(JSONArray denes, String name) {
		JSONObject d = new JSONObject();
		d.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, name);
		JSONArray words = new JSONArray();
		d.put("DeneWords", words);
		denes.put(d);
		return words;
	}

	private static JSONObject word(String name, String value, String units, String type) {
		return DenomeUtils.buildDeneWordJSONObject(name, value, units, type, true);
	}

	/** A number DeneWord, left out when the field is empty or not a number; remembered for the charts if remember. */
	private void number(JSONArray p, String teleonomeName, String deviceName, long millis, String wordName, String field,
			String units, boolean remember) {
		String v = field == null ? "" : field.trim();
		if (v.isEmpty()) return;
		double d;
		try {
			d = Double.parseDouble(v);
		} catch (NumberFormatException e) {
			return;
		}
		p.put(word(wordName, v, units, TeleonomeConstants.DATATYPE_DOUBLE));
		if (remember && mnemosyneManager != null) {
			Identity identity = new Identity(teleonomeName, TeleonomeConstants.NUCLEI_TELEPATHONS, deviceName, TeleonomeConstants.TELEPATHON_DENE_PURPOSE, wordName);
			try {
				mnemosyneManager.unwrapDouble(teleonomeName, millis, identity.toString(), TeleonomeConstants.DATATYPE_DOUBLE, d,
						TeleonomeConstants.REMEMBERED_DENEWORD_SOURCE_TELEPATHON, units == null ? "" : units);
			} catch (Exception e) {
				logger.warn("could not remember " + identity + ": " + e.getMessage());
			}
		}
	}

	private static long parseLong(String s) {
		try {
			return Long.parseLong(s.trim());
		} catch (Exception e) {
			return 0;
		}
	}
}
