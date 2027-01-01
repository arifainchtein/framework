package com.teleonome.framework.microcontroller.annabellemicrocontroller;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeUtils;
import com.teleonome.framework.denome.Identity;
import com.teleonome.framework.utils.Utils;

//
// Gloria solar pump controller (Projects/Gloria), added 2026-11-26. Gloria started as a copy of Langley and sent
// LangleyData until then, so it arrived here through LangleyDataDeserializer as "Device Type Id" Langley. It now
// sends its own GloriaData packet; Annabelle relays it as (SensorSampleStore.h, GloriaDataQueue):
//
// GloriaDataDeserializer#1#devicename#shortname#serial#secondsTime#batteryV#batterymA#solarV#solarmA#
//   runtimeH#overnightmAh#temperature#batteryTemperature#rtcBatV#chemistry#rssi#snr#operatingStatus#sleep#
//   wifiStatus#opMode#relay#pumpOn#auto#pumpFault#emergencyOpen#pumpReason#flowLpm#flowTotalL#sensors#
//   sensorsMissing#latitude#longitude#altitude#     (35 tokens: split("#") drops the empty one after the last #)
//   then, from Annabelle 28 (2026-12-10): batteryHot#batteryAlarmC#chargeStage#   (optional: older lines still parse)
//   and from Annabelle 32 (2027-01-01): notFitted# - bit 0 no pump, bit 1 no flow meter wired to Gloria itself
//
// The same name and serial number as before, so the device's chain is taken over, now as a Gloria. Its RS485
// sensor readings (soil probes, rain) come separately, as SensorSampleDeserializer lines.
//
public class GloriaDataDeserializer extends AnnabelleDeserializer {
	public static final int TOKEN_COUNT = 35;
	Logger logger;

	public GloriaDataDeserializer() {
		logger = Logger.getLogger(getClass());
	}

	private static double d(String[] t, int i) {
		try { return Double.parseDouble(t[i].replaceAll(" ", "")); } catch (Exception e) { return 0.0; }
	}

	private static int n(String[] t, int i) {
		try { return (int) Double.parseDouble(t[i].replaceAll(" ", "")); } catch (Exception e) { return 0; }
	}

	// Gloria.ino's ChargeStage, in order - keep in step. The BQ24650 in lead-acid mode holds one voltage for ever, so
	// "Float" is Gloria's name for absorption tapered to a trickle (the battery is full); "Complete" is LiFePO4 only.
	private static final String[] CHARGE_STAGES = { "Not Charging", "Bulk", "Absorption", "Float", "Complete" };

	// GloriaPumpRule.h's PumpReason, in order - keep in step
	private static final String[] PUMP_REASONS = { "idle", "on: rule", "on: manual START", "off: stop rule", "off: no rule",
			"off: stale data", "off: dry run (no flow)", "off: low battery", "off: manual time limit", "off: manual low battery" };

	@Override
	public JSONObject deserialise(String teleonomeName, String line) {
		JSONObject toReturn = new JSONObject();
		String[] tokens = line.split("#");
		logger.debug("GloriaDataDeserializer: tokens=" + tokens.length + " received=" + line);
		if (tokens.length < TOKEN_COUNT) {
			logger.debug("GloriaDataDeserializer: bad data received");
			return new JSONObject();
		}
		String deviceName = tokens[2];
		if (!isValidName(deviceName)) {
			logger.warn("GloriaDataDeserializer: rejecting packet - garbled device name: '" + deviceName + "'");
			return new JSONObject();
		}
		String shortName = tokens[3];
		String serialNumber = tokens[4];
		try {
			secondsTime = Long.parseLong(tokens[5].replaceAll(" ", ""));
		} catch (NumberFormatException e) {
			secondsTime = 0;
		}
		if (secondsTime == 0) {
			logger.warn("GloriaDataDeserializer: rejecting packet - unparseable seconds time '" + tokens[5] + "' for " + deviceName);
			return new JSONObject();
		}
		boolean timeCorrected = false;
		long now = System.currentTimeMillis();
		if (Math.abs(secondsTime * 1000 - now) > 3 * 60 * 1000) {
			secondsTime = now / 1000;
			timeCorrected = true;
		}
		sourceoriginaltime = secondsTime;

		double batteryVoltage = d(tokens, 6), batteryCurrentMa = d(tokens, 7), solarVoltage = d(tokens, 8), solarCurrentMa = d(tokens, 9);
		double estimatedRuntime = d(tokens, 10), overnightMah = d(tokens, 11), temperature = d(tokens, 12);
		double batteryTemperature = d(tokens, 13), rtcBatVolt = d(tokens, 14);
		int chemistry = n(tokens, 15);
		double rssi = d(tokens, 16), snr = d(tokens, 17);
		int operatingStatus = n(tokens, 18), sleepTime = n(tokens, 19), wifiStatus = n(tokens, 20), opMode = n(tokens, 21);
		int relay = n(tokens, 22), pumpOn = n(tokens, 23), autoMode = n(tokens, 24), pumpFault = n(tokens, 25);
		int emergencyOpen = n(tokens, 26), pumpReason = n(tokens, 27);
		double flowLpm = d(tokens, 28), flowTotal = d(tokens, 29);
		int sensors = n(tokens, 30), sensorsMissing = n(tokens, 31);
		double latitude = d(tokens, 32), longitude = d(tokens, 33), altitude = d(tokens, 34);

		toReturn.put("Name", deviceName);
		toReturn.put("Short Name", shortName);
		toReturn.put("Serial Number", serialNumber);
		String sentBy = sentByFrom(tokens);
		toReturn.put("Sent By", sentBy);
		String routes = routesFrom(tokens);
		toReturn.put("Routes", routes);
		toReturn.put("Raw Data", line);
		toReturn.put("Seconds Time", secondsTime);

		JSONArray denes = new JSONArray();
		toReturn.put("Denes", denes);

		JSONObject configurationDene = new JSONObject();
		denes.put(configurationDene);
		configurationDene.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, TeleonomeConstants.TELEPATHON_DENE_CONFIGURATION);
		JSONArray conf = new JSONArray();
		configurationDene.put("DeneWords", conf);
		conf.put(DenomeUtils.buildDeneWordJSONObject("Device Type Id", "Gloria", null, TeleonomeConstants.DATATYPE_STRING, true));
		conf.put(DenomeUtils.buildDeneWordJSONObject("Serial Number", serialNumber, null, TeleonomeConstants.DATATYPE_STRING, true));
		conf.put(DenomeUtils.buildDeneWordJSONObject("Battery Chemistry", chemistry == 1 ? "LiFePO4" : "Lead-Acid", null, TeleonomeConstants.DATATYPE_STRING, true));
		// same casing as LangleyDataDeserializer (read by GraveyardShift.java etc)
		conf.put(DenomeUtils.buildDeneWordJSONObject("Latitude", "" + latitude, null, TeleonomeConstants.DATATYPE_DOUBLE, true));
		conf.put(DenomeUtils.buildDeneWordJSONObject("longitude", "" + longitude, null, TeleonomeConstants.DATATYPE_DOUBLE, true));
		conf.put(DenomeUtils.buildDeneWordJSONObject("altitude", "" + altitude, null, TeleonomeConstants.DATATYPE_DOUBLE, true));

		JSONObject sensorDene = new JSONObject();
		denes.put(sensorDene);
		sensorDene.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, TeleonomeConstants.TELEPATHON_DENE_SENSORS);
		sensorDene.put("DeneWords", new JSONArray());

		JSONObject purposeDene = new JSONObject();
		denes.put(purposeDene);
		purposeDene.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, TeleonomeConstants.TELEPATHON_DENE_PURPOSE);
		JSONArray p = new JSONArray();
		purposeDene.put("DeneWords", p);
		p.put(DenomeUtils.buildDeneWordJSONObject("Sent By", sentBy, null, TeleonomeConstants.DATATYPE_STRING, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Routes", routes, null, TeleonomeConstants.DATATYPE_STRING, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Route Count", "" + routeCount(routes), null, TeleonomeConstants.DATATYPE_INTEGER, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Seconds Time", "" + secondsTime, null, TeleonomeConstants.DATATYPE_LONG, true));
		if (timeCorrected) {
			p.put(DenomeUtils.buildDeneWordJSONObject("Invalid Time", "true", null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
			p.put(DenomeUtils.buildDeneWordJSONObject("Source Original Time", "" + sourceoriginaltime, null, TeleonomeConstants.DATATYPE_LONG, true));
		}
		p.put(DenomeUtils.buildDeneWordJSONObject("Local Time", Utils.epochToLocalTimeString(secondsTime), null, TeleonomeConstants.DATATYPE_STRING, true));

		// A Gloria that only reads RS485 sensors (2027-01-01, token 38): no pump / flow words, so the pages leave them out.
		// Only when it is a number: an older Annabelle's line can have "sentby:" / "routes:" there instead.
		int notFitted = tokens.length > 38 && tokens[38].trim().matches("[0-3]") ? n(tokens, 38) : 0;
		boolean pumpFitted = (notFitted & 1) == 0, flowFitted = (notFitted & 2) == 0;
		p.put(DenomeUtils.buildDeneWordJSONObject("Pump Fitted", "" + pumpFitted, null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Flow Meter Fitted", "" + flowFitted, null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
		if (pumpFitted) {
		p.put(DenomeUtils.buildDeneWordJSONObject("Pump On", "" + (pumpOn == 1), null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Pump Mode", autoMode == 1 ? "AUTO" : "MANUAL", null, TeleonomeConstants.DATATYPE_STRING, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Pump Fault", "" + (pumpFault == 1), null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Emergency Switch Open", "" + (emergencyOpen == 1), null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Pump Reason", pumpReason >= 0 && pumpReason < PUMP_REASONS.length ? PUMP_REASONS[pumpReason] : "" + pumpReason, null, TeleonomeConstants.DATATYPE_STRING, true));
		}
		if (flowFitted) {
		p.put(DenomeUtils.buildDeneWordJSONObject("Flow Rate", "" + flowLpm, "L/min", TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Flow Total", "" + flowTotal, "L", TeleonomeConstants.DATATYPE_DOUBLE, true));
		}
		p.put(DenomeUtils.buildDeneWordJSONObject("RS485 Sensors", "" + sensors, null, TeleonomeConstants.DATATYPE_INTEGER, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("RS485 Sensors Missing", "" + sensorsMissing, null, TeleonomeConstants.DATATYPE_INTEGER, true));

		p.put(DenomeUtils.buildDeneWordJSONObject("Solar Voltage", "" + solarVoltage, "V", TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Solar Current", "" + solarCurrentMa, "mA", TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Battery Voltage", "" + batteryVoltage, "V", TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Battery Current", "" + batteryCurrentMa, "mA", TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Estimated Runtime", "" + estimatedRuntime, "hours", TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("RTC Battery Voltage", "" + rtcBatVolt, "V", TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Overnight Mah", "" + overnightMah, "mAh", TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Internal Temperature", "" + temperature, null, TeleonomeConstants.DATATYPE_DOUBLE, true));
		// only when token 37 is a number: an older Annabelle's line can have "sentby:" / "routes:" there instead
		if (tokens.length > 37 && tokens[37].trim().matches("-?\\d+")) {
			int stage = n(tokens, 37);
			p.put(DenomeUtils.buildDeneWordJSONObject("Charge Stage", stage >= 0 && stage < CHARGE_STAGES.length ? CHARGE_STAGES[stage] : "" + stage, null, TeleonomeConstants.DATATYPE_STRING, true));
		}
		if (batteryTemperature > -100 && batteryTemperature < 150) {
			p.put(DenomeUtils.buildDeneWordJSONObject("Battery Temperature", "" + batteryTemperature, "C", TeleonomeConstants.DATATYPE_DOUBLE, true));
		}
		// Battery over-temperature alarm (2026-12-10, tokens 35 and 36). Only when both are numbers, as for token 37: an
		// older Annabelle's line can have "sentby:" / "routes:" there instead. Battery Alarm Temperature 0 = the alarm is off.
		if (tokens.length > 36 && tokens[35].trim().matches("[01]") && tokens[36].trim().matches("-?\\d+(\\.\\d+)?")) {
			boolean batteryHot = n(tokens, 35) == 1;
			double batteryAlarmC = d(tokens, 36);
			p.put(DenomeUtils.buildDeneWordJSONObject("Battery Too Hot", "" + batteryHot, null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
			p.put(DenomeUtils.buildDeneWordJSONObject("Battery Alarm Temperature", "" + batteryAlarmC, "C", TeleonomeConstants.DATATYPE_DOUBLE, true));
			if (batteryHot) logger.warn("GloriaDataDeserializer: BATTERY TOO HOT on " + deviceName + ": " + batteryTemperature + " C, alarm at " + batteryAlarmC + " C");
		}
		p.put(DenomeUtils.buildDeneWordJSONObject("Relay Status", "" + (relay == 1), null, TeleonomeConstants.DATATYPE_BOOLEAN, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Operating Status", "" + operatingStatus, null, TeleonomeConstants.DATATYPE_INTEGER, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Sleep Time", "" + sleepTime, "s", TeleonomeConstants.DATATYPE_INTEGER, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Wifi Status", "" + wifiStatus, null, TeleonomeConstants.DATATYPE_INTEGER, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("Op Mode", "" + opMode, null, TeleonomeConstants.DATATYPE_INTEGER, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("rssi", "" + rssi, null, TeleonomeConstants.DATATYPE_DOUBLE, true));
		p.put(DenomeUtils.buildDeneWordJSONObject("snr", "" + snr, null, TeleonomeConstants.DATATYPE_DOUBLE, true));

		long timeMillis = secondsTime * 1000;
		Identity battery = new Identity(teleonomeName, TeleonomeConstants.NUCLEI_TELEPATHONS, deviceName, "Purpose", "Battery Voltage");
		aMnemosyneManager.unwrapDouble(teleonomeName, timeMillis, battery.toString(), TeleonomeConstants.DATATYPE_DOUBLE, batteryVoltage, TeleonomeConstants.REMEMBERED_DENEWORD_SOURCE_TELEPATHON, "V");
		Identity flow = new Identity(teleonomeName, TeleonomeConstants.NUCLEI_TELEPATHONS, deviceName, "Purpose", "Flow Rate");
		if (flowFitted) aMnemosyneManager.unwrapDouble(teleonomeName, timeMillis, flow.toString(), TeleonomeConstants.DATATYPE_DOUBLE, flowLpm, TeleonomeConstants.REMEMBERED_DENEWORD_SOURCE_TELEPATHON, "L/min");
		// 2026-12-10: the Power tab's 1h/24h/7d charts (Battery Current, Solar Voltage, Solar Current) had nothing to show:
		// only Battery Voltage and Flow Rate were remembered
		rememberPurpose(teleonomeName, deviceName, timeMillis, "Battery Current", batteryCurrentMa, "mA");
		rememberPurpose(teleonomeName, deviceName, timeMillis, "Solar Voltage", solarVoltage, "V");
		rememberPurpose(teleonomeName, deviceName, timeMillis, "Solar Current", solarCurrentMa, "mA");
		return toReturn;
	}

	private void rememberPurpose(String teleonomeName, String deviceName, long timeMillis, String word, double value, String units) {
		Identity identity = new Identity(teleonomeName, TeleonomeConstants.NUCLEI_TELEPATHONS, deviceName, "Purpose", word);
		aMnemosyneManager.unwrapDouble(teleonomeName, timeMillis, identity.toString(), TeleonomeConstants.DATATYPE_DOUBLE, value, TeleonomeConstants.REMEMBERED_DENEWORD_SOURCE_TELEPATHON, units);
	}
}
