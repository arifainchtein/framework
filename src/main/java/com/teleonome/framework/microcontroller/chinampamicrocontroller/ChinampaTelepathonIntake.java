package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.denome.Identity;
import com.teleonome.framework.exception.PersistenceException;
import com.teleonome.framework.hypothalamus.Hypothalamus;
import com.teleonome.framework.utils.Utils;

/**
 * 2026-12-21 (Module-Discovery-Design.pdf, section 4): what Chinampa does with a telepathon DeneChain once a module's
 * deserializer has made it (the water boards, later Nitro). Chinampa is a product of its own: this is its own copy of
 * what AnnabelleReader.readLine() does for Annabelle's devices, which is not touched and not used here (2026-12-21,
 * Ari: nothing in Annabelle changes for Chinampa). Copied from it:
 *   - the serial number / name guard against corrupted names, and renames accepted after RENAME_CONFIRMATIONS records;
 *   - carrying over the Denes a data record does not bring (Vital Signs, Device Identity, Power Profile, Sensor ...);
 *   - the freshness guard (a record not newer than the live one does not replace it);
 *   - storing the history, queueing for devices.digitalstables.com and publishing to the Heart.
 */
public class ChinampaTelepathonIntake {

	//
	// Rename detection for the serial-number guard: serial number -> the different name it last reported, and how
	// many records in a row reported it. Static so the streak survives a new ChinampaMicroController.
	//
	private static final int RENAME_CONFIRMATIONS = 3;
	private static final java.util.Map<String, String> RENAME_CANDIDATE_NAME = new java.util.concurrent.ConcurrentHashMap<String, String>();
	private static final java.util.Map<String, Integer> RENAME_CANDIDATE_COUNT = new java.util.concurrent.ConcurrentHashMap<String, Integer>();

	private final DenomeManager aDenomeManager;
	private final Hypothalamus hypothalamus;
	private final Logger logger;

	public ChinampaTelepathonIntake(DenomeManager denomeManager, Hypothalamus hypothalamus, Logger logger) {
		this.aDenomeManager = denomeManager;
		this.hypothalamus = hypothalamus;
		this.logger = logger != null ? logger : Logger.getLogger(ChinampaTelepathonIntake.class);
	}

	/**
	 * Takes one telepathon DeneChain (it must have a Name). line: what it was made from, only for the log.
	 */
	public synchronized void accept(JSONObject telepathon, long sourceoriginaltime, String line) {
		String telepathonName = telepathon.getString(TeleonomeConstants.DENE_NAME_ATTRIBUTE);
		// Occasional serial-line corruption truncates/garbles the device name
		// token (e.g. "TopTank" -> "TOPT", "Chinampa" -> "ghSUMP") while the
		// serial number token survives intact -- observed 2026-07-21/22, two
		// bad rows landed in telepathon_2026_7_21 as their own phantom
		// telepathons. Where the deserializer reports a Serial Number, reject
		// only if that serial number is already registered under a *different*
		// name (the actual corruption signature) -- a serial number never seen
		// before is treated as a legitimate new device and allowed to bootstrap
		// its own DeneChain. (An earlier version of this guard required an
		// exact name+serial match against an already-known telepathon, which
		// deadlocked every brand-new device: it could never become "known"
		// without first being accepted. Fixed 2026-07-24.) Deserializers that
		// don't report a Serial Number keep the prior unvalidated behaviour.
		boolean accept = true;
		if (telepathon.has("Serial Number")) {
			String serialNumber = telepathon.getString("Serial Number");
			String knownName = aDenomeManager.getKnownNameForSerial(serialNumber);
			accept = (knownName == null) || knownName.equals(telepathonName);
			if (accept) {
				RENAME_CANDIDATE_NAME.remove(serialNumber);
				RENAME_CANDIDATE_COUNT.remove(serialNumber);
			} else {
				//
				// A real rename (2026-11-18: HorseTrough reflashed and renamed FlowCross at
				// the factory) looks exactly like corruption to the check above, and was
				// rejected forever. Corruption garbles the name differently each time;
				// a rename repeats the same new name. So accept the new name once it has
				// arrived RENAME_CONFIRMATIONS times in a row for this serial number, and
				// rename the existing DeneChain in place (keeps its Vital Signs / Device
				// Identity / Power Profile Denes, which are carried over below).
				//
				int count = telepathonName.equals(RENAME_CANDIDATE_NAME.get(serialNumber))
						? RENAME_CANDIDATE_COUNT.get(serialNumber) + 1 : 1;
				RENAME_CANDIDATE_NAME.put(serialNumber, telepathonName);
				RENAME_CANDIDATE_COUNT.put(serialNumber, count);
				if (count >= RENAME_CONFIRMATIONS) {
					JSONObject oldChain = aDenomeManager.getDenomicElementByIdentity(
							new Identity(aDenomeManager.getDenomeName(), TeleonomeConstants.NUCLEI_TELEPATHONS, knownName));
					if (oldChain != null) {
						oldChain.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, telepathonName);
					}
					RENAME_CANDIDATE_NAME.remove(serialNumber);
					RENAME_CANDIDATE_COUNT.remove(serialNumber);
					accept = true;
					logger.warn("Telepathon renamed -- serialnumber='" + serialNumber + "' reported name='"
							+ telepathonName + "' in " + count + " consecutive records, accepting it in place of '"
							+ knownName + "'" + (oldChain == null ? " (old DeneChain not found)" : ""));
				} else {
					logger.warn("Telepathon record rejected -- serialnumber='" + serialNumber
							+ "' is already registered under name='" + knownName
							+ "' but this record reports name='" + telepathonName
							+ "' (corrupted device-name token, or a rename: " + count + "/" + RENAME_CONFIRMATIONS
							+ " consecutive records needed to accept it): " + line);
				}
			}
		}
		if (accept) {
			//
			// A data record replaces the device's whole chain - keep the "Vital Signs"
			// Dene (updated separately, see applyVitalSigns) so it isn't wiped every
			// pulse, and so the stored history row carries it too.
			//
			carryOverVitalSigns(telepathonName, telepathon);
			carryOverDene(telepathonName, telepathon, TeleonomeConstants.TELEPATHON_DENE_DEVICE_IDENTITY);
			carryOverDene(telepathonName, telepathon, TeleonomeConstants.TELEPATHON_DENE_POWER_PROFILE);
			// one "Sensor ..." Dene per RS485 sensor, if a module sends them separately
			carryOverDenesStartingWith(telepathonName, telepathon, "Sensor ");
			//
			// Freshness guard: a reading that is not newer than the live one (a module whose clock
			// has not moved, or the same reading read twice) does not replace it. storeTelepathon()
			// below checks for an existing row itself, so history is stored either way.
			//
			long existingSecondsTime = -1;
			try {
				existingSecondsTime = aDenomeManager.getTelepathonSecondsTime(telepathonName);
			} catch (JSONException je) {
				logger.warn("could not check existing telepathon timestamp for '" + telepathonName + "': " + Utils.getStringException(je));
			}
			if (existingSecondsTime >= sourceoriginaltime) {
				logger.debug("Telepathon '" + telepathonName + "' record (sourceoriginaltime=" + sourceoriginaltime
						+ ") is not newer than current live state (Seconds Time=" + existingSecondsTime
						+ ") -- skipping live-state overwrite, the same reading again");
			} else {
				aDenomeManager.removeDeneChain(TeleonomeConstants.NUCLEI_TELEPATHONS, telepathonName);
				aDenomeManager. injectDeneChainIntoNucleus(TeleonomeConstants.NUCLEI_TELEPATHONS,telepathon);
			}
			try {
				aDenomeManager.storeTelepathon(sourceoriginaltime,  telepathonName,  telepathon);
			} catch (PersistenceException e) {
				logger.warn(Utils.getStringException(e));
			}
			// queued for devices.digitalstables.com when the Denome has "Upload To DigitalStables"
			// = true; once per (serial, secondsTime), so a reading read twice is queued once. Never throws.
			com.teleonome.framework.microcontroller.digitalstablespublisher.DevicesOutbox.addReading(aDenomeManager, telepathon, sourceoriginaltime);
			hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_TELEPATHON_STATUS, telepathon.toString());
		}
	}

	// Copies the live chain's "Vital Signs" Dene into a freshly deserialized data chain.
	private void carryOverVitalSigns(String telepathonName, JSONObject telepathon) {
		carryOverDene(telepathonName, telepathon, TeleonomeConstants.TELEPATHON_DENE_VITAL_SIGNS);
	}

	// Copies the live chain's Dene called deneName into a freshly deserialized data chain, unless
	// the new chain already has one.
	private void carryOverDene(String telepathonName, JSONObject telepathon, String deneName) {
		try {
			JSONObject liveChain = aDenomeManager.getTelepathonDeneChain(telepathonName);
			if (liveChain == null || !liveChain.has("Denes") || !telepathon.has("Denes")) return;
			JSONArray newDenes = telepathon.getJSONArray("Denes");
			for (int i = 0; i < newDenes.length(); i++) {
				if (deneName.equals(newDenes.getJSONObject(i).optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE))) return;
			}
			JSONArray liveDenes = liveChain.getJSONArray("Denes");
			for (int i = 0; i < liveDenes.length(); i++) {
				JSONObject dene = liveDenes.getJSONObject(i);
				if (deneName.equals(dene.optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE))) {
					newDenes.put(new JSONObject(dene.toString()));
					return;
				}
			}
		} catch (JSONException e) {
			logger.warn("could not carry over " + deneName + " for " + telepathonName + ": " + Utils.getStringException(e));
		}
	}

	// carryOverDene for every live Dene whose name starts with prefix (the per-sensor "Sensor <model> <address>" Denes)
	private void carryOverDenesStartingWith(String telepathonName, JSONObject telepathon, String prefix) {
		try {
			JSONObject liveChain = aDenomeManager.getTelepathonDeneChain(telepathonName);
			if (liveChain == null || !liveChain.has("Denes")) return;
			JSONArray liveDenes = liveChain.getJSONArray("Denes");
			for (int i = 0; i < liveDenes.length(); i++) {
				String name = liveDenes.getJSONObject(i).optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE);
				if (name.startsWith(prefix)) carryOverDene(telepathonName, telepathon, name);
			}
		} catch (JSONException e) {
			logger.warn("could not carry over " + prefix + "* for " + telepathonName + ": " + Utils.getStringException(e));
		}
	}
}
