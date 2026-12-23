package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import java.util.HashMap;
import java.util.Map;

import org.apache.log4j.Logger;

/**
 * 2026-12-23 (Chinampa-HomePage-Design.pdf, sections 2 and 3): is each water reading good for the fish in the tank?
 * The Denome (ChinampaFish.sperm) says which fish it is and holds a profile per species:
 *   Purpose:Chinampa Settings:Fish:Fish             the chosen fish, the name of one of the profiles
 *   Purpose:Fish Profiles:<fish>:<reading> Green Minimum | Green Maximum | Yellow Minimum | Yellow Maximum
 * Inside the green range (limits included) is green, inside the yellow range is yellow, anything else is red. A limit
 * that is not in the profile is no limit (dissolved oxygen has no maximums). They are read each pulse, so choosing
 * another fish or changing a limit needs no restart.
 *
 * A pulse without a reading keeps the last value in the Denome, so its colour is kept too, for STALE_MILLIS; after
 * that, or when there never was a reading, or the fish has no profile, it is grey.
 */
public class ChinampaFishStatus {

	public static final String GREEN = "green";
	public static final String YELLOW = "yellow";
	public static final String RED = "red";
	public static final String GREY = "grey";
	public static final long STALE_MILLIS = 5 * 60 * 1000L;

	/** The value of a DeneWord of the Purpose nucleus, or null if it is not there. */
	public interface PurposeValues {
		Object get(String deneChain, String dene, String deneWord) throws Exception;
	}

	private static final class Reading {
		final double value;
		final long when;
		Reading(double value, long when) { this.value = value; this.when = when; }
	}

	private final PurposeValues purpose;
	private final Logger logger;
	private final Map<String, Reading> lastReadings = new HashMap<String, Reading>();
	private String lastProblem = "";  // to log only the changes

	public ChinampaFishStatus(PurposeValues purpose, Logger logger) {
		this.purpose = purpose;
		this.logger = logger;
	}

	/**
	 * @param readings the names of the readings, as in Water Quality and in the profiles (pH, Water Temperature ...)
	 * @param values   what the board sent for each, "" when it has none
	 * @return a colour for each. Never throws: a problem with the Denome must not cost the pulse its readings.
	 */
	public String[] statuses(String[] readings, String[] values, long now) {
		String[] result = new String[readings.length];
		String problem = "";
		String fish = "";
		try {
			Object chosen = purpose.get("Chinampa Settings", "Fish", "Fish");
			fish = chosen == null ? "" : chosen.toString().trim();
			if (fish.isEmpty()) problem = "no fish is chosen (Purpose:Chinampa Settings:Fish:Fish)";
		} catch (Exception e) {
			problem = "cannot read the chosen fish: " + e;
		}
		for (int i = 0; i < readings.length; i++) {
			result[i] = GREY;
			Double value = number(values[i]);
			if (value != null) lastReadings.put(readings[i], new Reading(value, now));
			Reading last = lastReadings.get(readings[i]);
			if (fish.isEmpty() || last == null || now - last.when > STALE_MILLIS) continue;
			try {
				Double greenMinimum = limit(fish, readings[i] + " Green Minimum");
				Double greenMaximum = limit(fish, readings[i] + " Green Maximum");
				if (greenMinimum == null && greenMaximum == null) {
					problem = "'" + fish + "' has no profile, or no green range, for " + readings[i];
					continue;
				}
				if (inside(last.value, greenMinimum, greenMaximum)) {
					result[i] = GREEN;
					continue;
				}
				// a side without a yellow limit goes straight from green to red
				Double yellowMinimum = limit(fish, readings[i] + " Yellow Minimum");
				Double yellowMaximum = limit(fish, readings[i] + " Yellow Maximum");
				if (yellowMinimum == null) yellowMinimum = greenMinimum;
				if (yellowMaximum == null) yellowMaximum = greenMaximum;
				result[i] = inside(last.value, yellowMinimum, yellowMaximum) ? YELLOW : RED;
			} catch (Exception e) {
				problem = "cannot read the profile of '" + fish + "' for " + readings[i] + ": " + e;
			}
		}
		if (!problem.equals(lastProblem)) {
			if (problem.isEmpty()) logger.info("Chinampa fish status: working again, fish=" + fish);
			else logger.warn("Chinampa fish status: " + problem);
			lastProblem = problem;
		}
		return result;
	}

	private static boolean inside(double value, Double minimum, Double maximum) {
		return (minimum == null || value >= minimum) && (maximum == null || value <= maximum);
	}

	private Double limit(String fish, String name) throws Exception {
		Object value = purpose.get("Fish Profiles", fish, name);
		if (value == null) return null;
		Double limit = number(value.toString());
		if (limit == null) throw new IllegalArgumentException(name + " is not a number: '" + value + "'");
		return limit;
	}

	private static Double number(String text) {
		if (text == null || text.trim().isEmpty()) return null;
		try {
			double value = Double.parseDouble(text.trim());
			return Double.isNaN(value) || Double.isInfinite(value) ? null : value;
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
