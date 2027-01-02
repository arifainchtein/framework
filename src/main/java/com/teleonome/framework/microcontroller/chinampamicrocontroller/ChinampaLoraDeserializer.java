package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeUtils;
import com.teleonome.framework.denome.Identity;
import com.teleonome.framework.mnemosyne.MnemosyneManager;
import com.teleonome.framework.utils.Utils;

/**
 * 2027-01-02: the Chinampa device (the greenhouse controller) as a telepathon DeneChain, from the reading the mother board
 * heard over LoRa. Chinampa's own, nothing of Annabelle's is used. The DeneWord names are the ones this device has on every
 * other Teleonome, because deviceviews' Chinampa card and its charts look for them.
 *
 * The line is the one of ChinampaDataSerializer (library DigitalStablesEsp32Lib), 0-based:
 *   1 type  2 name  3 short name  4 serial  5 group  6 sampling s  7 lat  8 lon  9 pump  10 solenoid  11 outflow
 *   12 Q factor  13-16 fish tank minimum, maximum, distance, height  17-20 the same for the sump  21 sump stale s
 *   22 fish stale s  23 alert  24 alert code  25 pump flow  26 board C  27 device time  28 RTC battery V  29 rssi  30 snr
 *   31 upload  32 s since pulse  33 checksum  34 LoRa  35 last upload  36 totp  37 fish data age  38 previous fish
 *   39 sump data age  40 previous sump  41-52 sensor flags  53 board C maximum  54 outdoor C  55 outdoor %  then "sentby:"
 */
public class ChinampaLoraDeserializer {

	private static final Logger logger = Logger.getLogger(ChinampaLoraDeserializer.class);
	/** A device clock further than this from the Pi's is not trusted: the time the board heard it is used and Invalid Time is set. */
	private static final long MAX_CLOCK_DIFFERENCE_SECONDS = 3 * 60;
	private static final String[] FLAGS = { "uTemp Too High", "Fish Tank Height Sudden Change", "Sump Trough Height Sudden Change",
			"Fish Tank Water Temperature Sudden Change", "Sump Trough Water Temperature Sudden Change", "TDS Sudden Change",
			"EC Sudden Change", "DO Sudden Change", "PH Sudden Change", "ORPSuddenChange" };

	private final MnemosyneManager mnemosyneManager;
	private long sourceoriginaltime;

	public ChinampaLoraDeserializer(MnemosyneManager mnemosyneManager) {
		this.mnemosyneManager = mnemosyneManager;
	}

	/** The time of the last chain made (seconds). */
	public long getSourceoriginaltime() {
		return sourceoriginaltime;
	}

	/** The telepathon for the answer's reading, or null if there is none or it has no proper name. nowSeconds: the Pi's time. */
	public JSONObject deserialise(String teleonomeName, ChinampaMotherAnswer answer, long nowSeconds) {
		if (!answer.hasReading()) return null;
		String[] t = answer.getReading();
		String name = t[2].trim();
		String serial = t[4].trim().toLowerCase();
		if (!name.matches("[\\x20-\\x7E]{2,}") || serial.isEmpty()) {
			logger.warn("ChinampaLoraDeserializer: no proper name or serial number: " + answer.getReadingLine());
			return null;
		}
		name = name.replace(":", "-");  // ':' separates the parts of an Identity

		long heardAt = nowSeconds - Math.max(0, answer.getAgeSeconds());
		long deviceTime = (long) ChinampaMotherAnswer.number(t[27], 0);
		boolean timeCorrected = deviceTime <= 0 || Math.abs(deviceTime - heardAt) > MAX_CLOCK_DIFFERENCE_SECONDS;
		long secondsTime = timeCorrected ? heardAt : deviceTime;
		sourceoriginaltime = secondsTime;
		String sentBy = "";
		for (int i = ChinampaMotherAnswer.READING_FIELDS; i < t.length; i++) {
			if (t[i].startsWith("sentby:")) sentBy = t[i].substring("sentby:".length()).trim();
		}

		JSONObject chain = new JSONObject();
		chain.put("Name", name);
		chain.put("Short Name", t[3].trim());
		chain.put("Serial Number", serial);
		chain.put("Sent By", sentBy);
		chain.put("Routes", sentBy.isEmpty() ? "direct" : sentBy);
		chain.put("Raw Data", answer.getReadingLine());
		chain.put("Seconds Time", secondsTime);
		JSONArray denes = new JSONArray();
		chain.put("Denes", denes);

		JSONArray c = dene(denes, TeleonomeConstants.TELEPATHON_DENE_CONFIGURATION);
		text(c, "Group identifier", t[5]);
		text(c, "Device Type Id", t[1].trim().isEmpty() ? "Chinampa" : t[1]);
		number(c, "Data Sampling Sec", t[6], null, TeleonomeConstants.DATATYPE_INTEGER);
		number(c, "Latitude", t[7], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(c, "longitude", t[8], null, TeleonomeConstants.DATATYPE_DOUBLE);

		JSONArray s = dene(denes, TeleonomeConstants.TELEPATHON_DENE_SENSORS);
		number(s, "Sump Trough Stale Data Seconds", t[21], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "Fish Tank Stale Data Seconds", t[22], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "Fish Tank Flow Sensor Q Factor", t[12], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "Minimum Fish Tank Level", t[13], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "Maximum Fish Tank Level", t[14], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "Fish Tank Height", t[16], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "Minimum Sump Trough Level", t[17], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "Maximum Sump Trough Level", t[18], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "Sump Trough Height", t[20], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(s, "u Temperature Maximum", t[53], null, TeleonomeConstants.DATATYPE_INTEGER);

		JSONArray p = dene(denes, TeleonomeConstants.TELEPATHON_DENE_PURPOSE);
		text(p, "Sent By", sentBy);
		text(p, "Routes", sentBy.isEmpty() ? "direct" : sentBy);
		number(p, "Route Count", "1", null, TeleonomeConstants.DATATYPE_INTEGER);
		number(p, "Seconds Time", "" + secondsTime, null, TeleonomeConstants.DATATYPE_LONG);
		text(p, "Local Time", Utils.epochToLocalTimeString(secondsTime));
		if (timeCorrected) {
			flag(p, "Invalid Time", true);
			number(p, "Source Original Time", "" + deviceTime, null, TeleonomeConstants.DATATYPE_LONG);
		}
		number(p, "Fish Tank Outflow Flow Rate", t[11], "l/m", TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "Pump Flow Rate", t[25], "l/m", TeleonomeConstants.DATATYPE_DOUBLE);
		flag(p, "Alert Status", on(t[23]));
		number(p, "Alert Code", t[24], null, TeleonomeConstants.DATATYPE_INTEGER);
		flag(p, "Pump Relay Status", on(t[9]));
		flag(p, "Fish Tank Outflow Solenoid Relay Status", on(t[10]));
		number(p, "Fish Tank Measured Height", t[15], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "Sump Trough Measured Height", t[19], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "PCB Temperature", t[26], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "RTC Battery Volt", t[28], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "rssi", t[29], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "snr", t[30], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "Digital Stables Upload", t[31], null, TeleonomeConstants.DATATYPE_INTEGER);
		number(p, "Seconds Since Last Pulse", t[32], null, TeleonomeConstants.DATATYPE_INTEGER);
		flag(p, "Lora Active", on(t[34]));
		number(p, "ds Last Upload", t[35], null, TeleonomeConstants.DATATYPE_LONG);
		number(p, "Seconds Since Last Fish Tank Data", t[37], null, TeleonomeConstants.DATATYPE_INTEGER);
		number(p, "Previous Fish Tank Measured Height", t[38], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "Seconds Since Last Sump Trough Data", t[39], null, TeleonomeConstants.DATATYPE_INTEGER);
		number(p, "Previous Sump Trough Measured Height", t[40], null, TeleonomeConstants.DATATYPE_DOUBLE);
		for (int i = 0; i < FLAGS.length; i++) flag(p, FLAGS[i], on(t[41 + i]));
		number(p, "Outdoor Temperature", t[54], null, TeleonomeConstants.DATATYPE_DOUBLE);
		number(p, "Outdoor Humidity", t[55], null, TeleonomeConstants.DATATYPE_DOUBLE);

		long millis = secondsTime * 1000;
		remember(teleonomeName, name, millis, "Fish Tank Measured Height", t[15], "");
		remember(teleonomeName, name, millis, "Sump Trough Measured Height", t[19], "");
		remember(teleonomeName, name, millis, "Fish Tank Outflow Flow Rate", t[11], "l/m");
		return chain;
	}

	private static boolean on(String s) {
		return "1".equals(s.trim());
	}

	private static JSONArray dene(JSONArray denes, String name) {
		JSONObject d = new JSONObject();
		d.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, name);
		JSONArray words = new JSONArray();
		d.put("DeneWords", words);
		denes.put(d);
		return words;
	}

	private static void text(JSONArray words, String name, String value) {
		words.put(DenomeUtils.buildDeneWordJSONObject(name, value.trim(), null, TeleonomeConstants.DATATYPE_STRING, true));
	}

	private static void flag(JSONArray words, String name, boolean value) {
		words.put(DenomeUtils.buildDeneWordJSONObject(name, "" + value, null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
	}

	/** Left out when the field is not a number (the device prints nan for what it does not have). */
	private static void number(JSONArray words, String name, String field, String units, String type) {
		if (Double.isNaN(ChinampaMotherAnswer.number(field, Double.NaN))) return;
		words.put(DenomeUtils.buildDeneWordJSONObject(name, field.trim(), units, type, true));
	}

	private void remember(String teleonomeName, String deviceName, long millis, String wordName, String field, String units) {
		double d = ChinampaMotherAnswer.number(field, Double.NaN);
		if (mnemosyneManager == null || Double.isNaN(d)) return;
		Identity identity = new Identity(teleonomeName, TeleonomeConstants.NUCLEI_TELEPATHONS, deviceName, TeleonomeConstants.TELEPATHON_DENE_PURPOSE, wordName);
		try {
			mnemosyneManager.unwrapDouble(teleonomeName, millis, identity.toString(), TeleonomeConstants.DATATYPE_DOUBLE, d,
					TeleonomeConstants.REMEMBERED_DENEWORD_SOURCE_TELEPATHON, units);
		} catch (Exception e) {
			logger.warn("could not remember " + identity + ": " + e.getMessage());
		}
	}
}
