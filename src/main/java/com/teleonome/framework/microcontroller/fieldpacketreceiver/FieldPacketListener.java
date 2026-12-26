package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executors;

import org.apache.log4j.Logger;
import org.json.JSONObject;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * The Field Packet Receiver's reception (2026-11-27): an HTTP listener of its own (the JDK's HttpServer, no new
 * dependency), running on its own threads, independent of the pulse and of the Async Cycle. It only checks the
 * packet's structure and stores it; the code is checked, and the packet unpacked and processed, in the Async Cycle
 * (FieldPacketReceiverWriter).
 *
 *   POST /fieldpacket          body: the zip; header X-Totp-Code: the sender's current TOTP code
 *        200 {"Status":"Received","Packet Id":..}  in the inbox with its code; checked and ingested at the next
 *                                                  Async Cycle
 *        200 {"Status":"Already Received",..}      the same Packet Id is waiting or was ingested (a re-send is
 *                                                  harmless; a re-send of a rejected packet replaces it)
 *        400 not a valid packet / type not accepted / no code, 413 too big, 503 the inbox is full
 *   GET  /fieldpacket/<packet id>   {"State": "Inbox" | "Ingested" | "Rejected" | "Unknown", "Reason"?} - only the
 *        state, never content, so it needs no code
 *   POST /fieldinputphoto[?input=<input id>]   body: a JPEG of an input's bag (2026-12-03); makes an addInput (or,
 *        with input, addInputPhoto) action - see handleInputPhoto
 *   POST /fieldplantphoto?record=<record id>[&note=<text>]   body: a JPEG of a plant or bed (2026-12-18, the camera
 *        button beside Irrigate / Fertilize): makes an addPlantPhoto action - a visit with that photo, which Claude
 *        analyses like a soil visit
 *   POST /fieldchat/start  {"Record Id"} - a new chat about that plant at once, no code (2026-12-19) -> {"Status": "Started", "Chat Id"}
 *   POST /fieldchat/<chat id>  {"Text"} - a question in a chat with Claude about a plant (2026-12-05, FieldChats); no
 *        code: the chat was started by a startChat action, which had one -> {"Status": "Thinking"} | {"Status": "Error", "Reason"}
 *   GET  /fieldrecords/...          read-only pages of the records (FieldRecordPages)
 *
 * Why the code is not checked here: the secret lives in Annabelle's ESP32 (VerifyUserCode, through the mother
 * microcontroller), and its serial port belongs to the Async Cycle - a second thread talking on it would mix its
 * bytes with AsyncData's. The ESP32 accepts codes up to 15 minutes old, so the Async Cycle checks it in time.
 */
public class FieldPacketListener {

	private static final Logger logger = Logger.getLogger(FieldPacketListener.class);
	public static final String TOTP_HEADER = "X-Totp-Code";

	private static final int MAX_WAITING = 20;  // packets in the inbox before more are refused
	// actions are small, and since 2026-12-04 the pages queue them without waiting, so many can be sent in one go
	private static final int MAX_WAITING_ACTIONS = 60;

	private final FieldPacketSettings settings;
	private HttpServer server;

	public FieldPacketListener(FieldPacketSettings s) {
		settings = s;
	}

	public void start() throws IOException {
		settings.inbox().mkdirs();
		settings.store().mkdirs();
		settings.rejected().mkdirs();
		settings.plants().mkdirs();
		server = HttpServer.create(new InetSocketAddress(settings.listenPort), 0);
		server.createContext("/fieldpacket", this::handlePacket);
		server.createContext("/fieldaction", this::handleAction);
		server.createContext("/fieldinputphoto", this::handleInputPhoto);
		server.createContext("/fieldplantphoto", this::handleInputPhoto);
		server.createContext("/fieldchat", this::handleChat);
		server.createContext("/fieldirrigation", this::handleIrrigation);
		final FieldRecordPages pages = new FieldRecordPages(settings);
		server.createContext("/fieldrecords", ex -> {
			try {
				pages.handle(ex);
			} catch (Throwable e) {  // Errors too (e.g. a class missing from the jar): answer, don't just drop
				logger.warn("Field record page failed: " + e);
				try {
					reply(ex, 500, status("Error", null, String.valueOf(e)));
				} catch (Throwable ignored) {
					ex.close();
				}
			}
		});
		server.setExecutor(Executors.newFixedThreadPool(2, r -> {
			Thread t = new Thread(r, "FieldPacketListener");
			t.setDaemon(true);
			return t;
		}));
		server.start();
		logger.info("Field Packet Receiver listening on port " + settings.listenPort);
	}

	public void stop() {
		if (server != null) server.stop(0);
	}

	private void handlePacket(HttpExchange ex) throws IOException {
		try {
			String path = ex.getRequestURI().getPath();
			if ("GET".equals(ex.getRequestMethod()) && path.startsWith("/fieldpacket/")) {
				String id = path.substring("/fieldpacket/".length());
				reply(ex, 200, FieldPacketStore.state(settings, id));
				return;
			}
			if (!"POST".equals(ex.getRequestMethod())) {
				reply(ex, 405, status("Error", null, "POST a packet zip to /fieldpacket"));
				return;
			}
			String code = ex.getRequestHeaders().getFirst(TOTP_HEADER);
			if (code == null || !code.trim().matches("[0-9]{6}")) {
				reply(ex, 400, status("Error", null, "no 6-digit code in " + TOTP_HEADER));
				return;
			}
			if (FieldPacketStore.waiting(settings) >= MAX_WAITING) {
				reply(ex, 503, status("Error", null, "the inbox is full - send again after the next Async Cycle"));
				return;
			}
			byte[] zip = readBody(ex.getRequestBody(), settings.maximumBytes);
			if (zip == null) {
				reply(ex, 413, status("Error", null, "larger than " + settings.maximumBytes / (1024 * 1024) + " MB"));
				return;
			}
			FieldPacket packet;
			try {
				packet = FieldPacket.open(zip);
				packet.check(settings.acceptedTypes);
			} catch (FieldPacketException e) {
				logger.warn("Field packet refused from " + ex.getRemoteAddress() + ": " + e.getMessage());
				reply(ex, 400, status("Error", null, e.getMessage()));
				return;
			}
			String id = packet.getPacketId();
			if (FieldPacketStore.known(settings, id)) {
				reply(ex, 200, status("Already Received", id, null));
				return;
			}
			FieldPacketStore.forgetRejected(settings, id);  // a re-send of a rejected packet replaces it
			FieldPacketStore.writeCode(settings, id, code.trim());
			File tmp = new File(settings.inbox(), id + ".zip.part");
			Files.write(tmp.toPath(), zip);
			Files.move(tmp.toPath(), new File(settings.inbox(), id + ".zip").toPath(), StandardCopyOption.ATOMIC_MOVE);
			logger.info("Field packet received: " + packet.getPacketType() + " " + id + " from " + packet.getSender() + ", "
					+ zip.length / 1024 + " KB");
			reply(ex, 200, status("Received", id, null).put("Packet Type", packet.getPacketType()));
		} catch (Throwable e) {
			logger.warn("Field packet reception failed: " + e);
			reply(ex, 500, status("Error", null, String.valueOf(e.getMessage())));
		}
	}

	// POST /fieldaction  JSON body {"Action", ...} (FieldRecordActions), header X-Totp-Code -> {"Status":"Received","Action Id"}
	// GET  /fieldaction/<id> -> {"State": "Inbox" | "Done" | "Rejected" | "Unknown", "Result"?, "Reason"?}
	// Like a packet, the action waits in the inbox until the Async Cycle has checked its code with the ESP32.
	private void handleAction(HttpExchange ex) throws IOException {
		try {
			String path = ex.getRequestURI().getPath();
			if ("GET".equals(ex.getRequestMethod()) && path.startsWith("/fieldaction/")) {
				reply(ex, 200, FieldPacketStore.state(settings, path.substring("/fieldaction/".length())));
				return;
			}
			if (!"POST".equals(ex.getRequestMethod())) {
				reply(ex, 405, status("Error", null, "POST an action to /fieldaction"));
				return;
			}
			String code = ex.getRequestHeaders().getFirst(TOTP_HEADER);
			if (code == null || !code.trim().matches("[0-9]{6}")) {
				reply(ex, 400, status("Error", null, "no 6-digit code in " + TOTP_HEADER));
				return;
			}
			if (FieldPacketStore.waiting(settings) >= MAX_WAITING_ACTIONS) {
				reply(ex, 503, status("Error", null, "the inbox is full - try again after the next Async Cycle"));
				return;
			}
			byte[] body = readBody(ex.getRequestBody(), 16 * 1024);
			JSONObject action;
			try {
				action = new JSONObject(new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8));
			} catch (Exception e) {
				reply(ex, 400, status("Error", null, "the action is not JSON"));
				return;
			}
			if (!FieldRecordActions.known(action.optString("Action"))) {
				reply(ex, 400, status("Error", null, "unknown action " + action.optString("Action")));
				return;
			}
			String id = "act-" + java.util.UUID.randomUUID();
			settings.inbox().mkdirs();
			// a pasted API key goes into its own owner-only file, never into the action (kept, logged) itself
			String key = action.has("Key") ? action.optString("Key").trim() : "";
			action.remove("Key");
			if (!key.isEmpty()) FieldPacketStore.writeSecret(settings, id, key);
			FieldPacketStore.writeCode(settings, id, code.trim());
			File tmp = new File(settings.inbox(), id + ".part");
			Files.write(tmp.toPath(), action.toString().getBytes(StandardCharsets.UTF_8));
			Files.move(tmp.toPath(), new File(settings.inbox(), id + FieldPacketStore.ACTION_EXTENSION).toPath(), StandardCopyOption.ATOMIC_MOVE);
			logger.info("Field record action received: " + action.optString("Action") + " " + id);
			reply(ex, 200, new JSONObject().put("Status", "Received").put("Action Id", id));
		} catch (Throwable e) {
			reply(ex, 500, status("Error", null, String.valueOf(e)));
		}
	}

	// POST /fieldinputphoto[?input=<input id>], body: the JPEG (the page shrinks it first), header X-Totp-Code
	// -> {"Status":"Received","Action Id"}, then like any action (GET /fieldaction/<id>). The photo waits in the inbox
	// as <action id>.jpg beside <action id>.action until the Async Cycle has checked the code.
	private static final int MAX_INPUT_PHOTO_BYTES = 8 * 1024 * 1024;
	private void handleInputPhoto(HttpExchange ex) throws IOException {
		try {
			if (!"POST".equals(ex.getRequestMethod())) {
				reply(ex, 405, status("Error", null, "POST a JPEG to /fieldinputphoto"));
				return;
			}
			String code = ex.getRequestHeaders().getFirst(TOTP_HEADER);
			if (code == null || !code.trim().matches("[0-9]{6}")) {
				reply(ex, 400, status("Error", null, "no 6-digit code in " + TOTP_HEADER));
				return;
			}
			if (FieldPacketStore.waiting(settings) >= MAX_WAITING) {
				reply(ex, 503, status("Error", null, "the inbox is full - try again after the next Async Cycle"));
				return;
			}
			String query = ex.getRequestURI().getRawQuery() == null ? "" : ex.getRequestURI().getRawQuery();
			boolean plant = ex.getRequestURI().getPath().startsWith("/fieldplantphoto");
			String inputId = !plant && query.startsWith("input=") ? query.substring("input=".length()) : "";
			if (!inputId.isEmpty() && !inputId.matches(FieldInputs.ID_PATTERN)) {
				reply(ex, 400, status("Error", null, "no such input " + inputId));
				return;
			}
			// a plant's photo (2026-12-18): ?record=<record id>&note=<text>
			String recordId = "", note = "";
			for (String kv : plant ? query.split("&") : new String[0]) {
				int eq = kv.indexOf('=');
				if (eq < 0) continue;
				String v = java.net.URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
				if (kv.startsWith("record=")) recordId = v;
				if (kv.startsWith("note=")) note = v.length() > 1000 ? v.substring(0, 1000) : v;
			}
			if (plant && !recordId.matches("[A-Za-z0-9_.-]+")) {
				reply(ex, 400, status("Error", null, "which plant or bed? (?record=<record id>)"));
				return;
			}
			byte[] jpeg = readBody(ex.getRequestBody(), MAX_INPUT_PHOTO_BYTES);
			if (jpeg == null) {
				reply(ex, 413, status("Error", null, "the photo is larger than " + MAX_INPUT_PHOTO_BYTES / (1024 * 1024) + " MB"));
				return;
			}
			try {
				FieldInputs.checkJpeg(jpeg);
			} catch (FieldPacketException e) {
				reply(ex, 400, status("Error", null, e.getMessage()));
				return;
			}
			settings.inbox().mkdirs();
			forgetOldPhotos();
			String id = "act-" + java.util.UUID.randomUUID();
			Files.write(new File(settings.inbox(), id + ".jpg").toPath(), jpeg);
			JSONObject action = new JSONObject().put("Action", plant ? "addPlantPhoto" : inputId.isEmpty() ? "addInput" : "addInputPhoto").put("Photo", id + ".jpg");
			if (!inputId.isEmpty()) action.put("Input Id", inputId);
			if (plant) action.put("Record Id", recordId).put("Note", note).put("Taken At", java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
			FieldPacketStore.writeCode(settings, id, code.trim());
			File tmp = new File(settings.inbox(), id + ".part");
			Files.write(tmp.toPath(), action.toString().getBytes(StandardCharsets.UTF_8));
			Files.move(tmp.toPath(), new File(settings.inbox(), id + FieldPacketStore.ACTION_EXTENSION).toPath(), StandardCopyOption.ATOMIC_MOVE);
			logger.info("Input photo received: " + action.optString("Action") + " " + id + ", " + jpeg.length / 1024 + " KB");
			reply(ex, 200, new JSONObject().put("Status", "Received").put("Action Id", id));
		} catch (Throwable e) {
			reply(ex, 500, status("Error", null, String.valueOf(e)));
		}
	}

	// POST /fieldchat/<chat id>, JSON body {"Text"}: FieldRecordChat answers on a thread of its own; the page polls
	// GET /fieldrecords/chat/<chat id>/json for the answer.
	private void handleChat(HttpExchange ex) throws IOException {
		try {
			if (!"POST".equals(ex.getRequestMethod())) {
				reply(ex, 405, status("Error", null, "POST a question to /fieldchat/<chat id>"));
				return;
			}
			String chatId = ex.getRequestURI().getPath().substring("/fieldchat".length()).replaceAll("^/+|/+$", "");
			byte[] body = readBody(ex.getRequestBody(), 32 * 1024);
			if (body == null) {
				reply(ex, 413, status("Error", null, "that question is too long"));
				return;
			}
			String text;
			try {
				text = new JSONObject(new String(body, StandardCharsets.UTF_8)).optString("Text");
			} catch (Exception e) {
				reply(ex, 400, status("Error", null, "the question is not JSON"));
				return;
			}
			if (chatId.equals("start")) {  // {"Record Id"}: a new chat, no code (2026-12-19)
				String recordId;
				try {
					recordId = new JSONObject(new String(body, StandardCharsets.UTF_8)).optString("Record Id");
				} catch (Exception e) {
					reply(ex, 400, status("Error", null, "not JSON"));
					return;
				}
				reply(ex, 200, FieldRecordChat.start(settings, recordId));
				return;
			}
			reply(ex, 200, FieldRecordChat.ask(settings, chatId, text));
		} catch (Throwable e) {  // e.g. the Anthropic SDK missing from the jar
			logger.warn("Chat question failed: " + e);
			reply(ex, 500, status("Error", null, String.valueOf(e)));
		}
	}

	// POST /fieldirrigation/start, JSON body {"Note"} (2026-12-27): IrrigationPlanner asks Claude for the week's irrigation
	// on a thread of its own; the page polls GET /fieldrecords/irrigation.json.
	private void handleIrrigation(HttpExchange ex) throws IOException {
		try {
			if (!"POST".equals(ex.getRequestMethod()) || !ex.getRequestURI().getPath().equals("/fieldirrigation/start")) {
				reply(ex, 405, status("Error", null, "POST to /fieldirrigation/start"));
				return;
			}
			byte[] body = readBody(ex.getRequestBody(), 16 * 1024);
			String note;
			try {
				note = new JSONObject(new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8)).optString("Note");
			} catch (Exception e) {
				reply(ex, 400, status("Error", null, "not JSON, or too long"));
				return;
			}
			reply(ex, 200, IrrigationPlanner.start(settings, note));
		} catch (Throwable e) {  // e.g. the Anthropic SDK missing from the jar
			logger.warn("Irrigation schedule failed: " + e);
			reply(ex, 500, status("Error", null, String.valueOf(e)));
		}
	}

	// Photos whose action was refused (a wrong code) stay behind in the inbox: gone after a day.
	private void forgetOldPhotos() {
		File[] old = settings.inbox().listFiles((d, name) -> name.matches(FieldRecordActions.PHOTO_PATTERN));
		for (int i = 0; old != null && i < old.length; i++) {
			if (System.currentTimeMillis() - old[i].lastModified() > 24 * 3600 * 1000L
					&& !new File(settings.inbox(), FieldPacketStore.idOf(old[i]) + FieldPacketStore.ACTION_EXTENSION).isFile()) old[i].delete();
		}
	}

	private static JSONObject status(String status, String id, String why) {
		JSONObject o = new JSONObject();
		o.put("Status", status);
		if (id != null) o.put("Packet Id", id);
		if (why != null) o.put("Reason", why);
		return o;
	}

	private static byte[] readBody(InputStream in, long max) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[65536];
		int n;
		while ((n = in.read(buf)) > 0) {
			out.write(buf, 0, n);
			if (out.size() > max) return null;
		}
		return out.toByteArray();
	}

	private static void reply(HttpExchange ex, int code, JSONObject body) throws IOException {
		byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		ex.sendResponseHeaders(code, b.length);
		try (OutputStream out = ex.getResponseBody()) {
			out.write(b);
		}
	}
}
