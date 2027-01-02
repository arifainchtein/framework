package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import java.util.Arrays;
import java.util.Locale;

/**
 * 2027-01-02: the mother board's answer to GetSensorData, taken apart, and the line it becomes for the pulse. The answer
 * (ChinampaMother.ino, sendSensorData()) is "ChinampaMother#...|ChinampaDataDeserializer#...": what the board knows, then
 * the last reading it heard from the Chinampa device over LoRa, in the format of ChinampaDataSerializer, or nothing.
 *
 * The pulse's line, 1-based (the Sensor Request Queue Positions in ChinampaMother.sperm; append only, never renumber):
 *   1 Mother Reachable      2 Fish Tank Depth cm    3 Sump Depth cm       4 Fish Tank Outflow l/min
 *   5 Pump (on / off)       6 Solenoid (open / closed)                    7 Alert Code (99 = none)
 *   8 Alert                 9 Alert Seconds        10 Controller Temperature C
 *  11 Reading Age s        12 LoRa RSSI dBm        13 LoRa SNR dB         14 Mother Firmware
 *  15 Mother Serial Number 16 Mother Uptime s
 *  17 Fish Tank Status     18 Sump Status          19 Pump Status         20 Chinampa Heard Status   21 Overall Status
 * An empty field keeps its last value in the Denome, so the colours (17 to 21) are never empty: grey = not known now.
 */
public class ChinampaMotherAnswer {

	public static final String PREFIX = "ChinampaMother#";
	public static final int PULSE_FIELDS = 21;
	private static final int HEADER_FIELDS = 16;
	/** ChinampaDataSerializer's line has 58 tokens; the last two are the "sentby:" and "routes:" ones. */
	static final int READING_FIELDS = 56;

	private final String[] header;
	private final String[] reading;  // null = the board has heard nothing since it started
	private final String readingLine;

	private ChinampaMotherAnswer(String[] header, String[] reading, String readingLine) {
		this.header = header;
		this.reading = reading;
		this.readingLine = readingLine;
	}

	/** null if the line is not a whole answer. */
	public static ChinampaMotherAnswer parse(String line) {
		if (line == null || !line.startsWith(PREFIX)) return null;
		int bar = line.indexOf('|');
		if (bar < 0) return null;
		String[] header = line.substring(0, bar).split("#", -1);
		if (header.length < HEADER_FIELDS) return null;
		String readingLine = line.substring(bar + 1).trim();
		String[] reading = null;
		if (readingLine.startsWith("ChinampaDataDeserializer#")) {
			reading = readingLine.replace("\u0000", "").split("#", -1);
			if (reading.length < READING_FIELDS) return null;  // cut short on the cable
		}
		return new ChinampaMotherAnswer(header, reading, readingLine);
	}

	public boolean hasReading() {
		return reading != null;
	}

	public String[] getReading() {
		return reading;
	}

	public String getReadingLine() {
		return readingLine;
	}

	/** Seconds since the board heard the reading, -1 = never. */
	public long getAgeSeconds() {
		return (long) number(header[4], -1);
	}

	/** Changes with every reading the board hears (its count and the device's own time), also after a restart of the board. */
	public String getReadingKey() {
		return reading == null ? "" : header[5] + "#" + reading[27];
	}

	public String toPulseLine() {
		String[] f = new String[PULSE_FIELDS];
		Arrays.fill(f, "");
		f[0] = "true";
		if (reading != null) {
			f[1] = depth(reading[16], reading[15]);
			f[2] = depth(reading[20], reading[19]);
			f[3] = reading[11].trim();
			f[4] = "1".equals(reading[9].trim()) ? "on" : "off";
			f[5] = "1".equals(reading[10].trim()) ? "open" : "closed";
			f[6] = reading[24].trim();
			f[7] = ChinampaAlerts.text((int) number(reading[24], ChinampaAlerts.NONE));
			f[8] = header[9].trim();
			f[9] = reading[26].trim();
			f[10] = header[4].trim();
			f[11] = reading[29].trim();
			f[12] = reading[30].trim();
		}
		f[13] = header[1].trim();
		f[14] = header[2].trim();
		f[15] = header[3].trim();
		f[16] = colour(header[10]);
		f[17] = colour(header[11]);
		f[18] = colour(header[12]);
		f[19] = colour(header[14]);
		f[20] = colour(header[8]);
		return String.join("#", f);
	}

	/** The line of a pulse in which the board did not answer: the readings keep their last values, the colours go grey. */
	public static String notReachablePulseLine() {
		String[] f = new String[PULSE_FIELDS];
		Arrays.fill(f, 0, 16, "");
		f[0] = "false";
		Arrays.fill(f, 16, PULSE_FIELDS, ChinampaFishStatus.GREY);
		return String.join("#", f);
	}

	private static String colour(String s) {
		s = s.trim();
		return s.equals(ChinampaFishStatus.GREEN) || s.equals(ChinampaFishStatus.YELLOW) || s.equals(ChinampaFishStatus.RED) ? s : ChinampaFishStatus.GREY;
	}

	/** The sensor looks down at the water: depth = height of the sensor - distance. Distance 0 = no reading. */
	private static String depth(String height, String distance) {
		double h = number(height, Double.NaN), d = number(distance, Double.NaN);
		if (Double.isNaN(h) || Double.isNaN(d) || d <= 0) return "";
		return String.format(Locale.ROOT, "%.1f", h - d);
	}

	static double number(String s, double otherwise) {
		try {
			double d = Double.parseDouble(s.trim());
			return Double.isNaN(d) || Double.isInfinite(d) ? otherwise : d;
		} catch (NumberFormatException e) {
			return otherwise;
		}
	}
}
