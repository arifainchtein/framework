package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.File;
import java.io.IOException;

import org.json.JSONObject;

/**
 * Changes a person makes to the field records (2026-11-27), from the record pages (FieldRecordPages). Like a packet,
 * an action arrives at the listener (POST /fieldaction, JSON body, X-Totp-Code header), waits in the inbox as
 * inbox/<action id>.action with its code, and is carried out in the Async Cycle once Annabelle's ESP32 has accepted
 * the code. Actions:
 *   {"Action": "createArea",     "Name"}
 *   {"Action": "renameArea",     "Name", "New Name"}
 *   {"Action": "deleteArea",     "Name"}                       its plants and beds stay, with no area
 *   {"Action": "setAreaCare",    "Name", "Irrigate Every Days", "Fertilize Every Days", "Irrigate At Temperature"}   the
 *                                area's settings (2026-12-18): how often it should be irrigated / fertilized ("" or 0 =
 *                                no rule), and the forecast degrees C that make a day need irrigating. They colour its pill.
 *                                Since 2026-12-20 also "Rain Counts" (true/false) and "Rain At Least mm" (empty = 5): a day
 *                                with that much rain counts as an irrigation of the whole area
 *   {"Action": "addRainfall",    "Date": "yyyy-MM-dd", "mm", "Note"}   rain on the site, typed in on the Today page
 *                                (2026-12-20, FieldSubjects.addRainfall); a rain gauge needs no action
 *   {"Action": "deleteRainfall", "Rain Id"}
 *   {"Action": "acceptSchedule", "Created Ms"}                 Claude's irrigation schedule made then is put in force
 *                                (2026-12-27, IrrigationSchedule); {"Action": "cancelSchedule"} ends it
 *   {"Action": "cancelScheduleDay", "Created Ms", "Area", "Day", "Note"}   one area needs no irrigation that day after all
 *   {"Action": "modifyScheduleDay", "Created Ms", "Area", "Day", "New Day", "Litres", "Note"}   other litres and / or
 *                                another day, or a cancelled day put back (2026-12-31, IrrigationSchedule.changeDay)
 *   {"Action": "fileArrival",    "Arrival Id", "Record Id"}    into an existing plant or bed, or
 *   {"Action": "fileArrival",    "Arrival Id", "Name", "Type": "Plant"|"Bed", "Area"}   into a new one
 *   {"Action": "fileArrivals",   "Arrivals": [{"Arrival Id", "Name"}], "Type", "Area", "Create Area"?}   several, each
 *                                into a new one, in one area (made first if "Create Area"); all or nothing.
 *                                An entry {"Arrival Id", "Record Id"} goes into that existing plant or bed, and a Name
 *                                Annabelle already has goes into that one: never a duplicate (2026-12-14)
 *   {"Action": "createSubjects", "Area", "Type": "Bed"|"Tree"|"Plant", "Names": [..], "Size"?}   new ones made on the
 *                                area's page, without a visit; all or nothing (2026-12-31)
 *   {"Action": "discardArrival", "Arrival Id"}                 kept in discarded/, not deleted
 *   {"Action": "moveSubject",    "Record Id", "Area"}          "" = no area
 *   {"Action": "renameSubject",  "Record Id", "Name"}          only the name shown; the id, visits and care stay
 *   {"Action": "deleteSubject",  "Record Id"}                  kept in plants-deleted/, not deleted
 *   {"Action": "setAnalysis",    "Enabled", "Model", "Effort"} + a key, kept apart (FieldPacketStore.writeSecret):
 *                                writes /home/pi/Teleonome/secrets/anthropic.key (owner-only, the folder too) when a key
 *                                came, and analysis.properties
 *   {"Action": "addCredit",      "Amount", "Note"}             credits bought in the Console (AnalysisSpend)
 *   {"Action": "setBalance",     "Amount"}                     the balance the Console shows: counting starts again
 * Inputs (2026-12-03, FieldInputs) - a photo comes to /fieldinputphoto (FieldPacketListener), which makes the action
 * and keeps the photo beside it in the inbox as <action id>.jpg ("Photo"):
 *   {"Action": "addInput",       "Photo"?}                     a new input; Claude reads its photo (InputIdentifier)
 *   {"Action": "addInputPhoto",  "Input Id", "Photo"}          another photo of it; Claude reads them all again
 *   {"Action": "identifyInput",  "Input Id"}                   Claude reads its photos again
 *   {"Action": "saveInput",      "Input Id", "Kind", "Name", "Brand", "Form", "Unit", "NPK", "Nutrients",
 *                                "Label Rate", "Description"}  checked by the farmer: Ready
 *   {"Action": "deleteInput",    "Input Id"}                   kept in inputs-deleted/
 *   {"Action": "addPlantPhoto",  "Record Id", "Photo", "Note", "Taken At"}   a photo of a plant or bed from the camera
 *                                button (2026-12-18, /fieldplantphoto): a visit of its own, no readings, for Claude to analyse
 *   {"Action": "careArea",       "Area", "Kind", "Litres" | "Inputs", "Time", "Note"}   the same care on every plant
 *                                and bed in the area (2026-12-11), one round, all or nothing; with "Record Ids": [..]
 *                                only those of them (2026-12-19, the Today page's buttons)
 *   {"Action": "startChat",      "Record Id"}                  a chat with Claude about it (FieldChats, 2026-12-05);
 *                                the result starts with the chat id, and the page opens the chat
 */
public class FieldRecordActions {

	public static final String[] ACTIONS = { "createArea", "renameArea", "deleteArea", "fileArrival", "discardArrival", "moveSubject", "deleteSubject", "setAnalysis", "addCredit", "setBalance",
			"addInput", "addInputPhoto", "identifyInput", "saveInput", "deleteInput", "addCare", "deleteCare", "setSize", "fileArrivals", "renameSubject", "startChat", "careArea", "setAreaCare", "addPlantPhoto",
			"addRainfall", "deleteRainfall", "acceptSchedule", "cancelSchedule", "cancelScheduleDay", "modifyScheduleDay", "createSubjects" };
	// the photo an input action brought, in the inbox beside it (FieldPacketListener.handleInputPhoto)
	public static final String PHOTO_PATTERN = "act-[0-9a-f-]{36}\\.jpg";
	public static final String KEY_FILE = "anthropic.key";

	// The Teleonome's secrets (2026-11-27): <Teleonome dir>/secrets/, owner-only - /home/pi/Teleonome/secrets/anthropic.key
	// (the Field Packets Directory is <Teleonome dir>/FieldPackets).
	public static File secretsDir(FieldPacketSettings s) {
		File teleonome = s.root.getAbsoluteFile().getParentFile();
		return new File(teleonome == null ? s.root : teleonome, "secrets");
	}

	public static File keyFile(FieldPacketSettings s) {
		return new File(secretsDir(s), KEY_FILE);
	}
	public static final String[] MODELS = { "claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5" };
	public static final String[] EFFORTS = { "low", "medium", "high", "xhigh", "max" };

	public static boolean known(String action) {
		for (String a : ACTIONS) if (a.equals(action)) return true;
		return false;
	}

	// Returns what was done, for the action's state; FieldPacketException when it can't be done (the reason is kept).
	public static String apply(FieldPacketSettings s, JSONObject a) throws FieldPacketException, IOException {
		return apply(s, a, null);
	}

	// key: the API key that came with a setAnalysis action, or null
	public static String apply(FieldPacketSettings s, JSONObject a, String key) throws FieldPacketException, IOException {
		String action = a.optString("Action");
		switch (action) {
		case "setAnalysis": {
			String model = a.optString("Model", MODELS[0]), effort = a.optString("Effort", "high");
			if (!java.util.Arrays.asList(MODELS).contains(model)) throw new FieldPacketException("unknown model " + model);
			if (!java.util.Arrays.asList(EFFORTS).contains(effort)) throw new FieldPacketException("unknown effort " + effort);
			File keyFile = keyFile(s);
			if (key != null && !key.isEmpty()) {
				File dir = secretsDir(s);
				dir.mkdirs();
				try {
					java.nio.file.Files.setPosixFilePermissions(dir.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
				} catch (UnsupportedOperationException e) {
					// not a POSIX file system
				}
				if (!key.matches("sk-ant-[A-Za-z0-9_-]{20,300}")) throw new FieldPacketException("that does not look like an Anthropic API key (sk-ant-...)");
				FieldPacketStore.writeOwnerOnly(keyFile, key);
			}
			boolean on = a.optBoolean("Enabled", true);
			if (on && !keyFile.isFile()) throw new FieldPacketException("no API key yet - paste one to turn analysis on");
			String props = "# written by the Field Records Analysis page " + FieldSubjects.now() + "\n"
					+ "provider=" + (on ? "claude" : "none") + "\nmodel=" + model + "\neffort=" + effort + "\napiKeyFile=" + keyFile.getAbsolutePath() + "\n";
			FieldPacketStore.writeOwnerOnly(new File(s.root, "analysis.properties")  /* FieldRecordAnalyzer.PROPERTIES_FILE; not touched here so the SDK isn't loaded */, props);
			return "Analysis " + (on ? "on, " + model + ", effort " + effort : "off") + (key != null && !key.isEmpty() ? ", new key saved" : "");
		}
		case "addCredit":
			return AnalysisSpend.addCredit(s, a.optString("Amount"), a.optString("Note", ""));
		case "setBalance":
			return AnalysisSpend.setBalance(s, a.optString("Amount"));
		case "createArea":
			FieldSubjects.createArea(s, a.optString("Name"));
			return "Area " + a.optString("Name").trim() + " created";
		case "renameArea":
			FieldSubjects.renameArea(s, a.optString("Name"), a.optString("New Name"));
			return "Area " + a.optString("Name") + " is now " + a.optString("New Name").trim();
		case "deleteArea":
			FieldSubjects.deleteArea(s, a.optString("Name"));
			return "Area " + a.optString("Name") + " deleted; its plants and beds have no area now";
		case "setAreaCare": {
			Boolean rain = a.has("Rain Counts") ? a.optBoolean("Rain Counts", false) : null;
			String rainMm = a.optString("Rain At Least mm", "").trim();
			FieldSubjects.setAreaCare(s, a.optString("Name"), a.optString("Irrigate Every Days", ""), a.optString("Fertilize Every Days", ""), a.optString("Irrigate At Temperature", ""), rain, rainMm);
			String irr = a.optString("Irrigate Every Days", "").trim(), fert = a.optString("Fertilize Every Days", "").trim(), hot = a.optString("Irrigate At Temperature", "").trim();
			return "Area " + a.optString("Name") + ": irrigate " + (irr.isEmpty() || irr.equals("0") ? "- no rule" : "every " + irr + " days")
					+ (hot.isEmpty() ? "" : ", and on days of " + hot + " C or more")
					+ ", fertilize " + (fert.isEmpty() || fert.equals("0") ? "- no rule" : "every " + fert + " days")
					+ (rain == null ? "" : rain ? ", rain of " + (rainMm.isEmpty() ? FieldSubjects.mm(FieldSubjects.DEFAULT_RAIN_AT_LEAST_MM) : rainMm) + " mm or more counts as irrigation" : ", rain does not count");
		}
		case "addRainfall":
			return FieldSubjects.addRainfall(s, a.optString("Date", ""), a.optString("mm", ""), a.optString("Note", ""));
		case "deleteRainfall":
			FieldSubjects.deleteRainfall(s, a.optString("Rain Id"));
			return "Rain entry deleted";
		case "acceptSchedule":
			return IrrigationSchedule.accept(s, a.optLong("Created Ms"));
		case "cancelSchedule":
			return IrrigationSchedule.cancel(s);
		case "cancelScheduleDay":
		case "modifyScheduleDay":
			return IrrigationSchedule.changeDay(s, a.optLong("Created Ms"), a.optString("Area"), a.optString("Day"), action.equals("cancelScheduleDay"),
					a.optString("New Day"), a.optDouble("Litres", Double.NaN), a.optString("Note", ""));
		case "createSubjects":
			return FieldSubjects.createSubjects(s, a.optString("Area"), a.optString("Type"), a.optJSONArray("Names"), a.optString("Size", ""));
		case "fileArrival": {
			String id = FieldSubjects.fileArrival(s, a.optString("Arrival Id"), a.optString("Record Id", ""), a.optString("Name"), a.optString("Type"), a.optString("Area", ""));
			return "Filed into " + id;
		}
		case "fileArrivals":
			return FieldSubjects.fileArrivals(s, a.optJSONArray("Arrivals"), a.optString("Type"), a.optString("Area", ""), a.optBoolean("Create Area", false));
		case "discardArrival":
			FieldSubjects.discardArrival(s, a.optString("Arrival Id"));
			return "Arrival discarded (kept in discarded/)";
		case "addInput": {
			String id = FieldInputs.create(s, photo(s, a));
			deletePhoto(s, a);
			return id + ": added" + (a.has("Photo") ? ", Claude reads the label next" : "");
		}
		case "addInputPhoto": {
			FieldInputs.addPhoto(s, a.optString("Input Id"), photo(s, a));
			deletePhoto(s, a);
			return a.optString("Input Id") + ": photo added, Claude reads the label again";
		}
		case "identifyInput":
			FieldInputs.identifyAgain(s, a.optString("Input Id"));
			return a.optString("Input Id") + ": Claude reads the label again";
		case "saveInput":
			FieldInputs.save(s, a.optString("Input Id"), a);
			return a.optString("Input Id") + ": " + a.optString("Name").trim() + " saved";
		case "deleteInput":
			FieldInputs.delete(s, a.optString("Input Id"));
			return a.optString("Input Id") + ": deleted (kept in inputs-deleted/)";
		case "addPlantPhoto": {
			String r = FieldSubjects.addPhotoVisit(s, a.optString("Record Id"), photo(s, a), a.optString("Note", ""), a.optString("Taken At", ""));
			deletePhoto(s, a);
			return r;
		}
		case "addCare":
			return FieldSubjects.addCare(s, a.optString("Record Id"), a);
		case "careArea":
			return FieldSubjects.careArea(s, a.optString("Area"), a);
		case "deleteCare":
			FieldSubjects.deleteCare(s, a.optString("Record Id"), a.optString("Care Id"));
			return a.optString("Record Id") + ": entry deleted";
		case "setSize":
			FieldSubjects.setSize(s, a.optString("Record Id"), a.optString("Size"));
			return a.optString("Record Id") + (a.optString("Size").trim().isEmpty() ? ": no size" : ": size " + a.optString("Size").trim());
		case "deleteSubject":
			return FieldSubjects.deleteSubject(s, a.optString("Record Id")) + " deleted (kept in plants-deleted/)";
		case "renameSubject":
			return FieldSubjects.renameSubject(s, a.optString("Record Id"), a.optString("Name"));
		case "startChat":
			return FieldChats.create(s, a.optString("Record Id"));
		case "moveSubject":
			FieldSubjects.setArea(s, a.optString("Record Id"), a.optString("Area", ""));
			return a.optString("Record Id") + (a.optString("Area", "").isEmpty() ? " has no area now" : " moved to " + a.optString("Area"));
		default:
			throw new FieldPacketException("unknown action " + action);
		}
	}

	// The photo an input action brought (null when it brought none); its file is in the inbox.
	private static byte[] photo(FieldPacketSettings s, JSONObject a) throws IOException, FieldPacketException {
		if (!a.has("Photo")) return null;
		String name = a.optString("Photo");
		File f = new File(s.inbox(), name);
		if (!name.matches(PHOTO_PATTERN) || !f.isFile()) throw new FieldPacketException("its photo is missing - send it again");
		return java.nio.file.Files.readAllBytes(f.toPath());
	}

	private static void deletePhoto(FieldPacketSettings s, JSONObject a) {
		String name = a.optString("Photo");
		if (name.matches(PHOTO_PATTERN)) new File(s.inbox(), name).delete();
	}
}
