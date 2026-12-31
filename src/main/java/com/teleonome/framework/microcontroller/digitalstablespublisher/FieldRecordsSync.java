package com.teleonome.framework.microcontroller.digitalstablespublisher;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

import org.apache.commons.io.FileUtils;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.teleonome.framework.microcontroller.fieldpacketreceiver.FieldPacketSettings;
import com.teleonome.framework.microcontroller.fieldpacketreceiver.FieldPacketStore;
import com.teleonome.framework.microcontroller.fieldpacketreceiver.FieldSubjects;
import com.teleonome.framework.microcontroller.fieldpacketreceiver.IrrigationSchedule;
import com.teleonome.framework.utils.Utils;

/**
 * Sends this Teleonome's Field Records to devices.digitalstables.com (2026-12-02), so the farm's page there shows the
 * same areas, plants and beds, visits, analyses and photos, read-only. Like {@link WaterNetworksSync}: they are made
 * and changed only here (the Field Packet Receiver, FieldSubjects), and the customer's page only shows them.
 * <p>
 * A whole set does not fit one message (devicesheart takes at most 64 KB), so it goes as items, each one message on
 * devices/&lt;login&gt;/fieldrecords, {"kind", "key", "hash", "teleonome", "sentAt", ...}:
 * <ul>
 * <li>"index" - {"areas": [names], "subjects": [{"recordId", "name", "type", "area", "created", "lastUpdated",
 *     "visits": [packet ids], "photos": [files], "size", "care": [as in record.json], "recommendation",
 *     "areaCare"?}]}: what exists now. areaCare (2026-12-18), on each plant or bed of an area that has care settings:
 *     {"irrigateEveryDays"?, "fertilizeEveryDays"?, "irrigateAtTemperature"?, "dayTemperature"?: {"date", "max"},
 *     "rainCounts"?, "rainAtLeastMm"?, "rain"?: {"yyyy-MM-dd": mm} the site's rain of the last 62 days (2026-12-20),
 *     "schedule"?: {"last": "yyyy-MM-dd", "days": {"yyyy-MM-dd": litres each},
 *     "cancelled"?: {"yyyy-MM-dd": {"litres", "note"}} (2026-12-31)} the accepted irrigation schedule while it
 *     is in force (2026-12-27, IrrigationSchedule), in place of the two irrigation rules} - so
 *     the farm page colours the area's pill as Annabelle does, with no new column in devicesheart's tables. devicesheart drops the visits and photos it has
 *     for this Teleonome that are not listed, so what is deleted or moved here goes there too.</li>
 * <li>"visit/&lt;record id&gt;/&lt;packet id&gt;" - {"recordId", "packetId", "visit"}: the visit as in record.json
 *     (readings, note, photo names, analyses). Sent again when it changes, e.g. when its analysis is added.</li>
 * <li>"photo/&lt;record id&gt;/&lt;file&gt;" - {"recordId", "file", "jpeg": base64}: a copy 1024 px on its long side,
 *     shrunk further only if it must, to fit the message size devicesheart takes. The originals stay here, where
 *     Claude analyses them.</li>
 * <li>"input/&lt;input id&gt;" - {"inputId", "input"} (2026-12-03): a fertilizer or the like, as in its input.json
 *     (FieldInputs); the index lists them as "inputs": [{"inputId", "photos": [files]}].</li>
 * <li>"inputphoto/&lt;input id&gt;/&lt;file&gt;" - {"inputId", "file", "jpeg": base64}: its bag, shrunk like a photo.</li>
 * </ul>
 * devicesheart says in each acknowledgement how big a message it takes ("maxMessageBytes"; a message over it makes the
 * broker drop the connection, and with it the readings). Photos wait until it has said so, and are made to fit it:
 * a 1024 px phone photo of leaves is 100-160 KB, so devicesheart wants max.message.bytes=262144 to send them at that
 * size (at its old 65536 they still go, at about 480 px).
 * At every "Publish To DigitalStables" the writer asks {@link #due} for the items devicesheart has not acknowledged
 * (index first, then visits, then photos), at most {@value #MESSAGES_PER_PULSE}; an item sent and not acknowledged
 * goes again after {@value #RESEND_UNACKED_MS} ms. The answer comes on devices/&lt;login&gt;/ack as
 * {"fieldRecordKey", "hash", "outcome"}. What was sent and acknowledged, item by item, is kept in {@value #STATE_FILE}
 * in the Teleonome folder; "Update Digital Stables" on the Field Records page empties it, so everything goes again.
 */
public class FieldRecordsSync {

	public static final String STATE_FILE = "DigitalStablesFieldRecords.info";
	public static final String TOPIC_LEAF = "fieldrecords";
	public static final int MESSAGES_PER_PULSE = 12;
	static final int MAX_JPEG_BYTES = 180000;  // 1024 px at quality 0.75 is up to ~160 KB; base64 makes it 4/3 bigger
	private static final int MESSAGE_OVERHEAD_BYTES = 2048;  // the JSON around the photo, and MQTT's own header
	private static final long RESEND_UNACKED_MS = 5 * 60 * 1000L;
	private static final File DEFAULT_ROOT = new File("/home/pi/Teleonome/FieldPackets");
	private static final String ID_PATTERN = "[A-Za-z0-9_.-]+";
	private static final Logger logger = Logger.getLogger(FieldRecordsSync.class);
	// why the last due() could not prepare an item, for the publish result (this class's log may go nowhere)
	static volatile String lastError = "";

	private FieldRecordsSync() {
	}

	/** One thing to send: its key, a hash of what it is now, and how to make its message (only when it is due). */
	private static abstract class Item {
		final String key, hash, area;  // area: the plant's or bed's area ("" for none, null for the index)

		Item(String key, String hash, String area) {
			this.key = key;
			this.hash = hash;
			this.area = area;
		}

		abstract JSONObject message(int maxMessageBytes) throws Exception;
	}

	/** The messages to send now, in order, at most max; empty when Digital Stables has everything. */
	public static synchronized List<JSONObject> due(String teleonome, int max) {
		lastError = "";
		List<JSONObject> out = new ArrayList<JSONObject>();
		try {
			List<Item> items = items(root());
			if (items.isEmpty()) return out;
			JSONObject state = readState();
			JSONObject acked = child(state, "Acked"), sent = child(state, "Sent");
			if (forgetGone(items, acked, sent)) writeState(state);
			long now = System.currentTimeMillis();
			int maxMessage = state.optInt("Max Message Bytes", 0);  // devicesheart's, from its acknowledgements
			for (Item it : items) {
				if (out.size() >= max) break;
				if ((it.key.startsWith("photo/") || it.key.startsWith("inputphoto/")) && maxMessage <= 0) continue;  // until devicesheart said how big it takes
				if (it.hash.equals(acked.optString(it.key, ""))) continue;
				JSONObject s = sent.optJSONObject(it.key);
				if (s != null && it.hash.equals(s.optString("Hash")) && now - s.optLong("At", 0) < RESEND_UNACKED_MS) continue;
				JSONObject m;
				try {
					m = it.message(maxMessage);
				} catch (Exception e) {
					// e.g. a photo that cannot be read: noted as sent, so it is tried again later instead of every pulse
					lastError = it.key + ": " + e.getClass().getSimpleName() + ": " + e.getMessage();
					logger.warn("field records: could not prepare " + it.key + ": " + e);
					sent.put(it.key, new JSONObject().put("Hash", it.hash).put("At", now).put("Error", String.valueOf(e.getMessage())));
					writeState(state);
					continue;
				}
				m.put("key", it.key);
				m.put("hash", it.hash);
				m.put("teleonome", teleonome);
				m.put("sentAt", now);
				out.add(m);
			}
		} catch (Exception e) {
			lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
			logger.warn("field records: could not prepare them for DigitalStables: " + Utils.getStringException(e));
		}
		return out;
	}

	/** Called once a message went to the broker. */
	public static synchronized void sent(JSONObject message) {
		JSONObject state = readState();
		child(state, "Sent").put(message.getString("key"), new JSONObject().put("Hash", message.getString("hash")).put("At", message.getLong("sentAt")));
		state.put("Sent At", message.getLong("sentAt"));
		writeState(state);
	}

	/** devicesheart's answer; true when it was about a field record item. */
	public static synchronized boolean onAck(JSONObject ack) {
		if (!ack.has("fieldRecordKey")) return false;
		JSONObject state = readState();
		String key = ack.getString("fieldRecordKey"), outcome = ack.optString("outcome", "");
		state.put("Outcome", outcome);
		state.put("Answered At", System.currentTimeMillis());
		if (ack.optInt("maxMessageBytes", 0) > 0) state.put("Max Message Bytes", ack.getInt("maxMessageBytes"));
		if (outcome.equals("stored")) {
			child(state, "Acked").put(key, ack.optString("hash", ""));
			child(state, "Sent").remove(key);
			state.put("Acked At", System.currentTimeMillis());
		} else {
			logger.warn("DigitalStables refused field record item " + key + ": " + outcome);
			state.put("Refused", key + ": " + outcome);
		}
		writeState(state);
		return true;
	}

	/** "Update Digital Stables": forget what was acknowledged, so the next pulses send everything again. */
	public static synchronized void requestResend() {
		JSONObject state = readState();
		state.remove("Acked");
		state.remove("Sent");
		state.remove("Refused");  // "Max Message Bytes" stays: it is devicesheart's setting, not what it has
		state.put("Requested At", System.currentTimeMillis());
		writeState(state);
	}

	/**
	 * "Send this area again" on an area's page (2026-12-03): forget what was acknowledged of that area's visits and
	 * photos, and of the index, so the next pulses send them again. The other areas stay as they are.
	 */
	public static synchronized void requestResend(String area) throws Exception {
		List<Item> items = items(root());
		JSONObject state = readState(), acked = child(state, "Acked"), sent = child(state, "Sent");
		for (Item it : items) {
			if (it.area == null || it.area.equals(area)) {
				acked.remove(it.key);
				sent.remove(it.key);
			}
		}
		state.remove("Refused");
		state.put("Requested At", System.currentTimeMillis());
		writeState(state);
	}

	/**
	 * For the Field Records page: {"Items", "Up To Date", "Sent At", "Acked At", "Requested At", "Answered At",
	 * "Outcome", "Refused"}. "Up To Date" counts the items Digital Stables acknowledged as they are now.
	 */
	public static synchronized JSONObject status() {
		return status((String) null);
	}

	/**
	 * The same for one area's visits and photos only (area null: everything, the index too), with "Visits To Go" and
	 * "Photos To Go" (2026-12-03, for the area page).
	 */
	public static synchronized JSONObject status(String area) {
		return status(it -> area == null || area.equals(it.area));
	}

	/** The same for the inputs and their bag photos only (2026-12-03, for the Inputs page). */
	public static synchronized JSONObject inputsStatus() {
		return status(it -> it.key.startsWith("input/") || it.key.startsWith("inputphoto/"));
	}

	private static JSONObject status(java.util.function.Predicate<Item> which) {
		JSONObject answer = new JSONObject();
		try {
			List<Item> items = items(root());
			JSONObject state = readState(), acked = child(state, "Acked");
			int count = 0, upToDate = 0, visitsToGo = 0, photosToGo = 0, inputsToGo = 0;
			for (Item it : items) {
				if (!which.test(it)) continue;
				count++;
				if (it.hash.equals(acked.optString(it.key, ""))) upToDate++;
				else if (it.key.startsWith("visit/")) visitsToGo++;
				else if (it.key.startsWith("photo/") || it.key.startsWith("inputphoto/")) photosToGo++;
				else if (it.key.startsWith("input/")) inputsToGo++;
			}
			answer.put("Items", count);
			answer.put("Up To Date", upToDate);
			answer.put("Visits To Go", visitsToGo);
			answer.put("Photos To Go", photosToGo);
			answer.put("Inputs To Go", inputsToGo);
			for (String k : new String[] { "Sent At", "Acked At", "Requested At", "Answered At" }) answer.put(k, state.optLong(k, 0));
			answer.put("Outcome", state.optString("Outcome", ""));
			answer.put("Refused", state.optString("Refused", ""));
		} catch (Exception e) {
			answer.put("Error", e.getClass().getSimpleName() + ": " + e.getMessage());
		}
		return answer;
	}

	// ---------------------------------------------------------------- the items

	static File root() {
		FieldPacketSettings s = FieldPacketSettings.current;
		return s != null ? s.root : DEFAULT_ROOT;
	}

	// An area's care settings for the farm page (2026-12-18, FieldSubjects.setAreaCare), or null when it has none.
	// dayTemperature: today's highest forecast as Annabelle keeps it (day-temperature.json), only when the area has a
	// temperature rule - the index changes when it does, so it goes again then.
	// rain (2026-12-20): on every area, for the calendar's rain chips; rainCounts / rainAtLeastMm when the area counts
	// rain as irrigation (FieldSubjects.lastRainDay)
	private static JSONObject careSettings(JSONObject area, File root, JSONObject rain, JSONObject accepted) {
		JSONObject c = new JSONObject();
		JSONObject days = IrrigationSchedule.acceptedDays(accepted, area.optString("Name"));
		if (days != null) {
			JSONObject litres = new JSONObject();
			for (String d : days.keySet()) litres.put(d, days.getJSONObject(d).optDouble("Litres"));
			JSONObject schedule = new JSONObject().put("last", IrrigationSchedule.lastDate(accepted)).put("days", litres);
			JSONObject off = IrrigationSchedule.cancelledDays(accepted, area.optString("Name")), cancelled = new JSONObject();
			for (String d : off.keySet()) cancelled.put(d, new JSONObject().put("litres", off.getJSONObject(d).optDouble("Litres")).put("note", off.getJSONObject(d).optString("Note")));
			if (cancelled.length() > 0) schedule.put("cancelled", cancelled);
			c.put("schedule", schedule);
		}
		if (rain != null && rain.length() > 0) c.put("rain", rain);
		if (FieldSubjects.rainCounts(area)) c.put("rainCounts", true).put("rainAtLeastMm", FieldSubjects.rainAtLeast(area));
		if (area.optInt("Irrigate Every Days", 0) > 0) c.put("irrigateEveryDays", area.optInt("Irrigate Every Days"));
		if (area.optInt("Fertilize Every Days", 0) > 0) c.put("fertilizeEveryDays", area.optInt("Fertilize Every Days"));
		if (area.has("Irrigate At Temperature")) {
			c.put("irrigateAtTemperature", area.optDouble("Irrigate At Temperature"));
			try {
				File f = new File(root, "day-temperature.json");
				JSONObject d = f.isFile() ? new JSONObject(FileUtils.readFileToString(f, StandardCharsets.UTF_8)) : null;
				if (d != null && d.has("Max") && java.time.LocalDate.now().toString().equals(d.optString("Date"))) {
					c.put("dayTemperature", new JSONObject().put("date", d.optString("Date")).put("max", d.optDouble("Max")));
				}
			} catch (Exception e) {
				// no temperature today: the rule waits
			}
		}
		return c.length() == 0 ? null : c;
	}

	// the index, then every visit, then every photo; read under the records' lock, photos made later (Item.message)
	private static List<Item> items(File root) throws Exception {
		List<Item> visits = new ArrayList<Item>(), photos = new ArrayList<Item>();
		JSONArray subjects = new JSONArray();
		JSONArray areas = new JSONArray();
		java.util.Map<String, JSONObject> areaCare = new java.util.HashMap<String, JSONObject>();   // area name -> its "areaCare"
		File[] dirs = new File(root, "plants").listFiles(File::isDirectory);
		if (dirs == null) return new ArrayList<Item>();
		Arrays.sort(dirs);
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File areasFile = new File(root, "areas.json");
			if (areasFile.isFile()) {
				JSONArray a = new JSONObject(FileUtils.readFileToString(areasFile, StandardCharsets.UTF_8)).optJSONArray("Areas");
				JSONObject rain = new JSONObject(), rainDays = FieldSubjects.rainDays(root);
				JSONObject accepted = IrrigationSchedule.accepted(root);
				String since = java.time.LocalDate.now().minusDays(62).toString();
				for (String day : rainDays.keySet()) if (day.compareTo(since) >= 0) rain.put(day, FieldSubjects.rainOn(rainDays, day));
				for (int i = 0; a != null && i < a.length(); i++) {
					JSONObject area = a.optJSONObject(i);
					if (area != null && !area.optString("Name").isEmpty()) areas.put(area.optString("Name"));
					JSONObject c = area == null ? null : careSettings(area, root, rain, accepted);
					if (c != null) areaCare.put(area.optString("Name"), c);
				}
			}
			for (File dir : dirs) {
				final String recordId = dir.getName();
				File recordFile = new File(dir, FieldPacketStore.RECORD_FILE);
				if (!recordId.matches(ID_PATTERN) || !recordFile.isFile()) continue;
				JSONObject record;
				try {
					record = new JSONObject(FileUtils.readFileToString(recordFile, StandardCharsets.UTF_8));
				} catch (Exception e) {
					logger.warn("field records: unreadable " + recordFile + ": " + e.getMessage());
					continue;
				}
				JSONObject subject = new JSONObject();
				subject.put("recordId", recordId);
				subject.put("name", record.optString("Plant"));
				subject.put("type", record.optString("Record Type", "Plant"));
				final String area = record.optString("Area", "");
				subject.put("area", area);
				subject.put("created", record.optString("Created", ""));
				subject.put("lastUpdated", record.optString("Last Updated", ""));
				// since 2026-12-03: its size and what was done to it (Irrigated / Fertilized), small enough to ride in the index
				subject.put("size", record.optString("Size", ""));
				subject.put("care", record.optJSONArray("Care") == null ? new JSONArray() : record.getJSONArray("Care"));
				if (areaCare.containsKey(area)) subject.put("areaCare", areaCare.get(area));
				JSONObject rec = com.teleonome.framework.microcontroller.fieldpacketreceiver.FieldRecordPages.recommendation(record);
				if (rec != null) subject.put("recommendation", rec);
				JSONArray visitIds = new JSONArray(), photoFiles = new JSONArray();
				JSONArray recordVisits = record.optJSONArray("Visits");
				for (int i = 0; recordVisits != null && i < recordVisits.length(); i++) {
					final JSONObject visit = recordVisits.optJSONObject(i);
					if (visit == null) continue;
					final String packetId = visit.optString("Packet Id");
					if (!packetId.matches(ID_PATTERN)) continue;
					visitIds.put(packetId);
					final String visitText = visit.toString();
					visits.add(new Item("visit/" + recordId + "/" + packetId, hash(visitText), area) {
						JSONObject message(int maxMessageBytes) {
							return new JSONObject().put("kind", "visit").put("recordId", recordId).put("packetId", packetId).put("visit", new JSONObject(visitText));
						}
					});
					JSONArray visitPhotos = visit.optJSONArray("Photos");
					for (int p = 0; visitPhotos != null && p < visitPhotos.length(); p++) {
						final String file = visitPhotos.optJSONObject(p) == null ? "" : visitPhotos.getJSONObject(p).optString("File");
						final File photo = new File(dir, file);
						if (!file.matches(ID_PATTERN) || !photo.isFile()) continue;
						photoFiles.put(file);
						// a photo never changes in place: its size and time say whether it is the one acknowledged
						photos.add(new Item("photo/" + recordId + "/" + file, photo.length() + "-" + photo.lastModified(), area) {
							JSONObject message(int maxMessageBytes) throws IOException {
								byte[] jpeg = shrink(photo, Math.min(MAX_JPEG_BYTES, (maxMessageBytes - MESSAGE_OVERHEAD_BYTES) / 4 * 3));
								return new JSONObject().put("kind", "photo").put("recordId", recordId).put("file", file)
										.put("jpeg", Base64.getEncoder().encodeToString(jpeg));
							}
						});
					}
				}
				subject.put("visits", visitIds);
				subject.put("photos", photoFiles);
				subjects.put(subject);
			}
		}
		// the inputs (2026-12-03): fertilizers and the like, and the photos of their bags
		List<Item> inputs = new ArrayList<Item>(), inputPhotos = new ArrayList<Item>();
		JSONArray inputList = new JSONArray();
		File[] inputDirs = new File(root, "inputs").listFiles(f -> f.isDirectory() && f.getName().matches("in-[0-9a-f]{8}"));
		if (inputDirs != null) {
			Arrays.sort(inputDirs);
			synchronized (FieldPacketStore.RECORD_LOCK) {
				for (File dir : inputDirs) {
					final String inputId = dir.getName();
					File inputFile = new File(dir, "input.json");
					if (!inputFile.isFile()) continue;
					JSONObject input;
					try {
						input = new JSONObject(FileUtils.readFileToString(inputFile, StandardCharsets.UTF_8));
					} catch (Exception e) {
						logger.warn("field records: unreadable " + inputFile + ": " + e.getMessage());
						continue;
					}
					final String inputText = input.toString();
					inputs.add(new Item("input/" + inputId, hash(inputText), null) {
						JSONObject message(int maxMessageBytes) {
							return new JSONObject().put("kind", "input").put("inputId", inputId).put("input", new JSONObject(inputText));
						}
					});
					JSONArray files = new JSONArray(), list = input.optJSONArray("Photos");
					for (int p = 0; list != null && p < list.length(); p++) {
						final String file = list.optJSONObject(p) == null ? "" : list.getJSONObject(p).optString("File");
						final File photo = new File(dir, file);
						if (!file.matches(ID_PATTERN) || !photo.isFile()) continue;
						files.put(file);
						inputPhotos.add(new Item("inputphoto/" + inputId + "/" + file, photo.length() + "-" + photo.lastModified(), null) {
							JSONObject message(int maxMessageBytes) throws IOException {
								byte[] jpeg = shrink(photo, Math.min(MAX_JPEG_BYTES, (maxMessageBytes - MESSAGE_OVERHEAD_BYTES) / 4 * 3));
								return new JSONObject().put("kind", "inputphoto").put("inputId", inputId).put("file", file)
										.put("jpeg", Base64.getEncoder().encodeToString(jpeg));
							}
						});
					}
					inputList.put(new JSONObject().put("inputId", inputId).put("photos", files));
				}
			}
		}
		final JSONObject index = new JSONObject().put("kind", "index").put("areas", areas).put("subjects", subjects).put("inputs", inputList);
		final String indexText = index.toString();
		List<Item> all = new ArrayList<Item>();
		all.add(new Item("index", hash(indexText), null) {
			JSONObject message(int maxMessageBytes) {
				return new JSONObject(indexText);
			}
		});
		all.addAll(visits);
		all.addAll(inputs);
		all.addAll(photos);
		all.addAll(inputPhotos);
		return all;
	}

	// The photo, as a JPEG of at most maxBytes: 1024 px on its long side first, smaller and plainer until it fits.
	static byte[] shrink(File photo, int maxBytes) throws IOException {
		if (maxBytes < 8000) throw new IOException("devicesheart takes too small a message for a photo (" + maxBytes + " bytes of JPEG)");
		BufferedImage source = ImageIO.read(photo);
		if (source == null) throw new IOException("not an image ImageIO can read");
		int[] sides = { 1024, 800, 640, 480, 360 };
		float[] qualities = { 0.75f, 0.6f, 0.45f };
		for (int side : sides) {
			double scale = Math.min(1.0, side / (double) Math.max(source.getWidth(), source.getHeight()));
			int w = Math.max(1, (int) Math.round(source.getWidth() * scale)), h = Math.max(1, (int) Math.round(source.getHeight() * scale));
			BufferedImage small = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
			Graphics2D g = small.createGraphics();
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
			g.drawImage(source, 0, 0, w, h, null);
			g.dispose();
			for (float q : qualities) {
				byte[] jpeg = jpeg(small, q);
				if (jpeg.length <= maxBytes) return jpeg;
			}
		}
		throw new IOException("could not get it under " + maxBytes + " bytes");
	}

	private static byte[] jpeg(BufferedImage image, float quality) throws IOException {
		Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
		if (!writers.hasNext()) throw new IOException("no JPEG writer");
		ImageWriter writer = writers.next();
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ImageOutputStream out = ImageIO.createImageOutputStream(bytes)) {
			writer.setOutput(out);
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(quality);
			writer.write(null, new IIOImage(image, null, null), param);
		} finally {
			writer.dispose();
		}
		return bytes.toByteArray();
	}

	// ---------------------------------------------------------------- state

	// drops what is kept about items that are gone (a visit discarded, a plant renamed); true when something was
	private static boolean forgetGone(List<Item> items, JSONObject acked, JSONObject sent) {
		Set<String> keys = new HashSet<String>();
		for (Item it : items) keys.add(it.key);
		boolean changed = false;
		for (JSONObject o : new JSONObject[] { acked, sent }) {
			for (String k : new ArrayList<String>(o.keySet())) {
				if (!keys.contains(k)) {
					o.remove(k);
					changed = true;
				}
			}
		}
		return changed;
	}

	private static JSONObject child(JSONObject state, String name) {
		JSONObject o = state.optJSONObject(name);
		if (o == null) {
			o = new JSONObject();
			state.put(name, o);
		}
		return o;
	}

	static String hash(String text) throws Exception {
		return WaterNetworksSync.hash(text);
	}

	static File stateFile() {
		return new File(Utils.getLocalDirectory() + STATE_FILE);
	}

	static JSONObject readState() {
		try {
			File f = stateFile();
			if (f.isFile()) return new JSONObject(FileUtils.readFileToString(f, StandardCharsets.UTF_8));
		} catch (Exception e) {
			logger.warn("field records: unreadable " + STATE_FILE + ", starting again: " + e.getMessage());
		}
		return new JSONObject();
	}

	static void writeState(JSONObject state) {
		try {
			File f = stateFile(), tmp = new File(f.getPath() + ".tmp");
			FileUtils.writeStringToFile(tmp, state.toString(1), StandardCharsets.UTF_8);
			Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		} catch (Exception e) {
			logger.warn("field records: could not write " + STATE_FILE + ": " + e.getMessage());
		}
	}
}
