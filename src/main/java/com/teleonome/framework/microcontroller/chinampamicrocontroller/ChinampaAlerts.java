package com.teleonome.framework.microcontroller.chinampamicrocontroller;

/**
 * 2027-01-02: what the Chinampa device's alert codes say, in the words of its own page (chinampa/web/index.html). The
 * codes are set in chinampa.ino; a new one needs a line here, and in ChinampaMother's AlertRules.h.
 */
public final class ChinampaAlerts {

	public static final int NONE = 99;

	private static final String[] TEXTS = {
		"Starting up",
		"Fish tank data stale",
		"Sump data stale",
		"Fish tank and sump data stale",
		"Solenoid open but outflow under 2 L/min",
		"Sump too low",
		"System low on water",
		"Fish tank sensor: no reading",
		"Sump sensor: no reading",
		"Fish tank and sump sensors: no reading",
		"Sump at its ceiling - solenoid held closed",
		"SYSTEM PAUSE: fish tank level did not drop with the solenoid open",
		"SYSTEM PAUSE: solenoid open longer than the water budget",
		"SYSTEM PAUSE: fish tank level did not rise with the pump on",
		"Test alert",
		"Sump high - solenoid held closed",
		"Fish tank sensor fault - its reading is not believed",
		"Fish tank sensor reading not believed"
	};

	private ChinampaAlerts() {
	}

	public static String text(int code) {
		if (code == NONE) return "None";
		return code >= 0 && code < TEXTS.length ? TEXTS[code] : "Alert " + code;
	}
}
