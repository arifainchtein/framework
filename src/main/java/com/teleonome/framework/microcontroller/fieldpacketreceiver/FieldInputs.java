package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Inputs (2026-12-03): what is put on the plants and beds - a fertilizer, an Epsom salt, a compost - shared by all of
 * them. An input starts from a photo of its bag or bottle: Claude reads the label (InputIdentifier), the farmer checks
 * and corrects what it read, and from then on the input can be chosen when fertilizing (the care entries, next).
 *
 * On disk, under the Field Packets Directory, beside plants/:
 *   inputs/<input id>/input.json   {"Input Id", "State", "Kind", "Name", "Brand", "Form": "Solid"|"Liquid",
 *                                   "Unit": "g"|"ml", "NPK", "Nutrients", "Label Rate", "Description", "Photos":
 *                                   [{"File", "Added"}], "Identification": {"Created", "Model", "Cost USD",
 *                                   "Confidence", "Unreadable"}, "Error", "Created", "Last Updated"}
 *   inputs/<input id>/photo_<n>.jpg the bag, as the page sent it (already shrunk by the browser)
 *   inputs-deleted/<input id>/     a deleted input, kept
 * State: "Identifying" (Claude is to read its photos), "To Check" (read, or made by hand: the farmer checks it),
 * "Ready" (checked and saved), "Failed" (Claude could not read it - "Error" says why; fill it in, or try again).
 * Every read-modify-write is under FieldPacketStore.RECORD_LOCK.
 */
public class FieldInputs {

	public static final String INPUT_FILE = "input.json";
	public static final String STATE_IDENTIFYING = "Identifying", STATE_TO_CHECK = "To Check", STATE_READY = "Ready", STATE_FAILED = "Failed";
	public static final String[] KINDS = { "Fertilizer", "Soil amendment", "Pest or disease control", "Other" };
	public static final String[] FORMS = { "Solid", "Liquid" };
	public static final String ID_PATTERN = "in-[0-9a-f]{8}";
	public static final int MAX_PHOTOS = 6;
	// the fields a person may set (saveInput), and their longest
	static final String[][] FIELDS = { { "Kind", "40" }, { "Name", "120" }, { "Brand", "120" }, { "Form", "10" }, { "Unit", "4" },
			{ "NPK", "40" }, { "Nutrients", "1500" }, { "Label Rate", "1500" }, { "Description", "4000" } };

	public static File dir(FieldPacketSettings s) {
		return new File(s.root, "inputs");
	}

	// An input's folder, or null when the id is not one.
	public static File dir(FieldPacketSettings s, String inputId) {
		return inputId != null && inputId.matches(ID_PATTERN) ? new File(dir(s), inputId) : null;
	}

	// One of an input's photos, or null - never a path outside its folder.
	public static File photo(FieldPacketSettings s, String inputId, String file) {
		File d = dir(s, inputId);
		if (d == null || file == null || !file.matches("photo_[0-9]{1,3}\\.jpg")) return null;
		File f = new File(d, file);
		return f.isFile() ? f : null;
	}

	public static JSONObject read(FieldPacketSettings s, String inputId) throws IOException {
		File d = dir(s, inputId);
		if (d == null || !new File(d, INPUT_FILE).isFile()) return null;
		synchronized (FieldPacketStore.RECORD_LOCK) {
			return FieldSubjects.readJson(new File(d, INPUT_FILE));
		}
	}

	// Every input, by name (those without one yet first, newest first).
	public static List<JSONObject> list(FieldPacketSettings s) throws IOException {
		List<JSONObject> out = new ArrayList<JSONObject>();
		File[] dirs = dir(s).listFiles(f -> f.isDirectory() && f.getName().matches(ID_PATTERN));
		if (dirs == null) return out;
		synchronized (FieldPacketStore.RECORD_LOCK) {
			for (File d : dirs) {
				File f = new File(d, INPUT_FILE);
				if (!f.isFile()) continue;
				try {
					out.add(FieldSubjects.readJson(f));
				} catch (Exception e) {
					// a half-written file: skipped until it is whole
				}
			}
		}
		out.sort((a, b) -> {
			String na = a.optString("Name"), nb = b.optString("Name");
			if (na.isEmpty() != nb.isEmpty()) return na.isEmpty() ? -1 : 1;
			if (na.isEmpty()) return b.optString("Created").compareTo(a.optString("Created"));
			return na.compareToIgnoreCase(nb);
		});
		return out;
	}

	// A new input, from a photo of its bag (Claude reads it next) or, without one, empty for the farmer to fill in.
	public static String create(FieldPacketSettings s, byte[] jpeg) throws IOException, FieldPacketException {
		if (jpeg != null) checkJpeg(jpeg);
		String id = "in-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 8);
		File d = dir(s, id);
		synchronized (FieldPacketStore.RECORD_LOCK) {
			d.mkdirs();
			JSONObject input = new JSONObject().put("Input Id", id).put("Kind", KINDS[0]).put("Name", "").put("Created", FieldSubjects.now())
					.put("Last Updated", FieldSubjects.now()).put("Photos", new JSONArray());
			if (jpeg != null) {
				addPhotoFile(d, input, jpeg);
				input.put("State", STATE_IDENTIFYING);
			} else {
				input.put("State", STATE_TO_CHECK);
			}
			FieldPacketStore.writeJson(new File(d, INPUT_FILE), input);
		}
		return id;
	}

	// Another photo (e.g. the back of the bag, where the analysis and the rates are): Claude reads them all again.
	public static void addPhoto(FieldPacketSettings s, String inputId, byte[] jpeg) throws IOException, FieldPacketException {
		checkJpeg(jpeg);
		synchronized (FieldPacketStore.RECORD_LOCK) {
			JSONObject input = mustRead(s, inputId);
			if (input.getJSONArray("Photos").length() >= MAX_PHOTOS) throw new FieldPacketException("an input keeps at most " + MAX_PHOTOS + " photos");
			addPhotoFile(dir(s, inputId), input, jpeg);
			input.put("State", STATE_IDENTIFYING);
			input.remove("Error");
			write(s, input);
		}
	}

	// "Identify again": Claude reads its photos again (what the farmer saved is replaced by what Claude reads).
	public static void identifyAgain(FieldPacketSettings s, String inputId) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			JSONObject input = mustRead(s, inputId);
			if (input.getJSONArray("Photos").length() == 0) throw new FieldPacketException("it has no photo to read - add one");
			input.put("State", STATE_IDENTIFYING);
			input.remove("Error");
			write(s, input);
		}
	}

	// The farmer's check: the fields as they are now; the input is Ready.
	public static void save(FieldPacketSettings s, String inputId, JSONObject fields) throws IOException, FieldPacketException {
		String name = fields.optString("Name").trim();
		if (name.isEmpty()) throw new FieldPacketException("give it a name");
		synchronized (FieldPacketStore.RECORD_LOCK) {
			JSONObject input = mustRead(s, inputId);
			for (String[] f : FIELDS) {
				if (!fields.has(f[0])) continue;
				String v = fields.optString(f[0]).trim();
				if (v.length() > Integer.parseInt(f[1])) v = v.substring(0, Integer.parseInt(f[1]));
				input.put(f[0], v);
			}
			if (!Arrays.asList(KINDS).contains(input.optString("Kind"))) input.put("Kind", KINDS[KINDS.length - 1]);
			if (!Arrays.asList(FORMS).contains(input.optString("Form"))) input.put("Form", FORMS[0]);
			if (!input.optString("Unit").equals("g") && !input.optString("Unit").equals("ml")) input.put("Unit", input.optString("Form").equals("Liquid") ? "ml" : "g");
			input.put("State", STATE_READY);
			input.remove("Error");
			write(s, input);
		}
	}

	// Kept in inputs-deleted/, not deleted.
	public static void delete(FieldPacketSettings s, String inputId) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			mustRead(s, inputId);
			File to = new File(new File(s.root, "inputs-deleted"), inputId);
			to.getParentFile().mkdirs();
			Files.move(dir(s, inputId).toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
		}
	}

	// What Claude read (InputIdentifier): the fields, unless the farmer saved the input meanwhile; then To Check.
	static void identified(FieldPacketSettings s, String inputId, JSONObject fields, JSONObject identification) throws IOException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			JSONObject input = read(s, inputId);
			if (input == null || !STATE_IDENTIFYING.equals(input.optString("State"))) return;
			for (String[] f : FIELDS) if (fields.has(f[0])) input.put(f[0], fields.optString(f[0]).trim());
			input.put("Identification", identification);
			input.put("State", STATE_TO_CHECK);
			input.remove("Error");
			write(s, input);
		}
	}

	static void failed(FieldPacketSettings s, String inputId, String why) throws IOException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			JSONObject input = read(s, inputId);
			if (input == null || !STATE_IDENTIFYING.equals(input.optString("State"))) return;
			input.put("State", STATE_FAILED);
			input.put("Error", why);
			write(s, input);
		}
	}

	// ---------------------------------------------------------------- inside

	private static JSONObject mustRead(FieldPacketSettings s, String inputId) throws IOException, FieldPacketException {
		JSONObject input = read(s, inputId);
		if (input == null) throw new FieldPacketException("there is no input " + inputId);
		return input;
	}

	private static void write(FieldPacketSettings s, JSONObject input) throws IOException {
		input.put("Last Updated", FieldSubjects.now());
		FieldPacketStore.writeJson(new File(dir(s, input.getString("Input Id")), INPUT_FILE), input);
	}

	private static void addPhotoFile(File d, JSONObject input, byte[] jpeg) throws IOException {
		JSONArray photos = input.getJSONArray("Photos");
		int n = 1;
		while (new File(d, "photo_" + n + ".jpg").exists()) n++;
		String name = "photo_" + n + ".jpg";
		Files.write(new File(d, name).toPath(), jpeg);
		photos.put(new JSONObject().put("File", name).put("Added", FieldSubjects.now()));
	}

	static void checkJpeg(byte[] b) throws FieldPacketException {
		if (b == null || b.length < 4 || (b[0] & 0xff) != 0xff || (b[1] & 0xff) != 0xd8 || (b[2] & 0xff) != 0xff) {
			throw new FieldPacketException("the photo is not a JPEG");
		}
	}
}
