package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.messages.BetaBase64ImageSource;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaImageBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.MessageCreateParams;

/**
 * Answers the questions of a chat about a plant (2026-12-05, FieldChats): POST /fieldchat/<chat id> {"Text"}
 * (FieldPacketListener) -> ask(), which adds the question, marks the chat Pending and answers it on a thread of its
 * own, so a slow answer never holds one of the listener's two threads. The page polls the chat until Pending is
 * false. The first message carries the newest visit's photos and the record snapshot (cached: every later question
 * re-sends it), then the conversation so far. Model and key from analysis.properties, like the analyses;
 * effort from chatEffort (default medium - a chat should answer in seconds, not minutes). Every request is logged in
 * analysis-log.jsonl and its cost counted in AnalysisSpend.
 */
public class FieldRecordChat {

	private static final Logger logger = Logger.getLogger(FieldRecordChat.class);

	private static final String SYSTEM_PROMPT = String.join("\n",
			"You are a horticulturist helping a farmer in Victoria, Australia (southern hemisphere) look after his plants.",
			"He is asking you about one plant, or one raised bed (its soil and whatever grows in it). His first message",
			"carries its whole record as it stands now: soil probe readings from each visit, his notes, photos from the",
			"newest visit, your earlier analyses and advice, his care log (waterings and feeds), the rain measured on the site,",
			"and the weather forecast. The forecast covers about 5 days, and its last day may be only a few night hours.",
			"",
			"About the probe: a 7-in-1 RS485 soil probe pushed into the soil at root depth. Moisture is volumetric %,",
			"temperature is soil temperature in C, EC is in uS/cm, pH is soil pH. Its N, P and K (mg/kg) are estimated by",
			"the probe from EC, not measured, so treat them as a rough guide and never as a lab result. Every value depends on",
			"moisture, so compare visits at similar moisture.",
			"",
			"Answer his questions conversationally, in plain words, and keep answers short unless he asks for detail. Ground",
			"what you say in the record - quote the readings, dates and care entries that matter - and say plainly when the",
			"record or the photos can't answer something, and what he could check or measure to find out.");

	private static final java.util.Set<String> busy = new java.util.HashSet<String>();

	// The listener's POST: {"Status": "Thinking"} or {"Status": "Error", "Reason"}.
	// POST /fieldchat/start {"Record Id"} (2026-12-19, Ari: the code and the wait for the Async Cycle were too much):
	// the chat is made at once, with no code, and the page opens it. Spending stays bounded per chat by OPEN_FOR_MS and
	// MAX_QUESTIONS, as before.
	public static JSONObject start(final FieldPacketSettings s, String recordId) throws Exception {
		recordId = recordId == null ? "" : recordId.trim();
		if (recordId.isEmpty()) return error("Which plant or bed?");
		final Properties p = FieldRecordAnalyzer.properties(s);
		if (!"claude".equalsIgnoreCase(p.getProperty("provider", "none").trim())) return error("Claude is off - turn it on in Field Records > Analysis.");
		String result;
		try {
			result = FieldChats.create(s, recordId);
		} catch (FieldPacketException e) {
			return error(e.getMessage());
		}
		String chatId = result.split(":", 2)[0];
		return new JSONObject().put("Status", "Started").put("Chat Id", chatId);
	}

	public static JSONObject ask(final FieldPacketSettings s, final String chatId, String text) throws Exception {
		text = text == null ? "" : text.trim();
		if (text.isEmpty()) return error("Type a question first.");
		if (text.length() > FieldChats.MAX_QUESTION_CHARS) return error("That is too long - " + FieldChats.MAX_QUESTION_CHARS + " characters at most.");
		final Properties p = FieldRecordAnalyzer.properties(s);
		if (!"claude".equalsIgnoreCase(p.getProperty("provider", "none").trim())) return error("Claude is off - turn it on in Field Records > Analysis.");
		synchronized (FieldChats.LOCK) {
			JSONObject chat = FieldChats.read(s, chatId);
			if (chat == null) return error("There is no such chat.");
			if (!FieldChats.open(chat)) return error("This chat is closed - start a new one from the plant's page.");
			if (chat.optBoolean("Pending") || busy.contains(chatId)) return error("Claude is still answering the last question.");
			chat.getJSONArray("Messages").put(new JSONObject().put("Role", "user").put("Text", text).put("At", FieldSubjects.now()));
			chat.put("Pending", true);
			FieldChats.write(s, chat);
			busy.add(chatId);
		}
		Thread t = new Thread(() -> {
			try {
				answer(s, p, chatId);
			} catch (Throwable e) {
				logger.warn("Chat " + chatId + " failed: " + e);
			} finally {
				synchronized (FieldChats.LOCK) {
					busy.remove(chatId);
				}
			}
		}, "FieldRecordChat");
		t.setDaemon(true);
		t.start();
		return new JSONObject().put("Status", "Thinking");
	}

	private static JSONObject error(String why) {
		return new JSONObject().put("Status", "Error").put("Reason", why);
	}

	private static void answer(FieldPacketSettings s, Properties p, String chatId) throws Exception {
		JSONObject chat = FieldChats.read(s, chatId);
		JSONArray messages = chat.getJSONArray("Messages");
		String question = messages.getJSONObject(messages.length() - 1).optString("Text");
		String model = p.getProperty("model", "claude-opus-5-5").trim(), effort = p.getProperty("chatEffort", "medium").trim();
		JSONObject log = new JSONObject().put("At", FieldSubjects.now()).put("Kind", "Chat").put("Plant", chat.optString("Plant"))
				.put("Record Id", chat.optString("Record Id")).put("Chat Id", chatId).put("Model Asked", model).put("Effort", effort).put("Prompt", question);
		long started = System.currentTimeMillis();
		long aiWork = AiActivity.start("Chat", chat.optString("Plant") + ": " + (question.length() > 60 ? question.substring(0, 60) + "..." : question));
		JSONObject reply = new JSONObject().put("Role", "assistant");
		String failure = null;
		try {
			MessageCreateParams.Builder b = MessageCreateParams.builder()
					.model(model)
					.maxTokens(8000L)
					.system(SYSTEM_PROMPT)
					.thinking(BetaThinkingConfigAdaptive.builder().build())
					.outputConfig(BetaOutputConfig.builder().effort(FieldRecordAnalyzer.effort(effort)).build())
					.addBeta("server-side-fallback-2026-07-01")
					.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
			int photos = conversation(s, chat, b);
			log.put("Photos Sent", photos);
			AnthropicClient client = FieldRecordAnalyzer.client(p);
			BetaMessage response = client.beta().messages().create(b.build());
			StringBuilder text = new StringBuilder();
			response.content().forEach(block -> block.text().ifPresent(t -> text.append(t.text())));
			if (response.stopReason().isPresent() && response.stopReason().get().equals(BetaStopReason.REFUSAL) && text.length() == 0) {
				text.append("(The model declined to answer this.)");
			}
			long in = response.usage().inputTokens(), out = response.usage().outputTokens();
			long cacheRead = response.usage().cacheReadInputTokens().orElse(0L), cacheWrite = response.usage().cacheCreationInputTokens().orElse(0L);
			String cost = AnalysisSpend.cost(response.model().toString(), model, in, out, cacheRead, cacheWrite).toPlainString();
			reply.put("Text", text.toString().trim()).put("At", FieldSubjects.now()).put("Model", response.model().toString()).put("Cost USD", cost);
			log.put("Ok", true).put("Model", response.model().toString()).put("Stop Reason", response.stopReason().map(Object::toString).orElse(""))
					.put("Usage", new JSONObject().put("Input Tokens", in).put("Output Tokens", out).put("Cache Read Tokens", cacheRead).put("Cache Write Tokens", cacheWrite))
					.put("Cost USD", cost).put("Answer", reply.optString("Text"));
			AnalysisSpend.addSpend(s, "Chat: " + chat.optString("Plant"), response.model().toString(), new java.math.BigDecimal(cost));
		} catch (Throwable e) {
			failure = String.valueOf(e.getMessage() == null ? e : e.getMessage());
			log.put("Ok", false).put("Error", String.valueOf(e));
			logger.warn("Chat " + chatId + " could not be answered: " + e);
		} finally {
			AiActivity.end(aiWork);
			log.put("Seconds", (System.currentTimeMillis() - started) / 1000.0);
			FieldRecordAnalyzer.appendLog(s, log);
		}
		synchronized (FieldChats.LOCK) {
			chat = FieldChats.read(s, chatId);
			messages = chat.getJSONArray("Messages");
			if (failure == null) {
				messages.put(reply);
			} else {
				messages.getJSONObject(messages.length() - 1).put("Failed", true).put("Error", failure);
			}
			chat.put("Pending", false);
			FieldChats.write(s, chat);
		}
	}

	// The messages for the request: the first question carries the photos and the record (cached), then the turns
	// so far. Failed questions are left out (they had no answer). Returns how many photos went.
	private static int conversation(FieldPacketSettings s, JSONObject chat, MessageCreateParams.Builder b) throws Exception {
		JSONArray messages = chat.getJSONArray("Messages");
		boolean first = true;
		int sent = 0;
		for (int i = 0; i < messages.length(); i++) {
			JSONObject m = messages.getJSONObject(i);
			if ("assistant".equals(m.optString("Role"))) {
				b.addAssistantMessage(m.optString("Text"));
				continue;
			}
			if (m.optBoolean("Failed")) continue;
			if (!first) {
				b.addUserMessage(m.optString("Text"));
				continue;
			}
			first = false;
			List<BetaContentBlockParam> content = new ArrayList<BetaContentBlockParam>();
			JSONArray photos = chat.optJSONArray("Photos");
			for (int j = 0; photos != null && j < photos.length(); j++) {
				File f = FieldPacketStore.recordFile(s, chat.optString("Record Id"), photos.getJSONObject(j).optString("File"));
				if (f == null) continue;
				content.add(BetaContentBlockParam.ofImage(BetaImageBlockParam.builder()
						.source(BetaBase64ImageSource.builder()
								.mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG)
								.data(Base64.getEncoder().encodeToString(Files.readAllBytes(f.toPath())))
								.build())
						.build()));
				sent++;
			}
			String record = "The record as it stands now" + (sent > 0 ? "; " + sent + " photo(s) from the newest visit are above" : "") + ":\n\n" + chat.optString("Context");
			content.add(BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(record)
					.cacheControl(BetaCacheControlEphemeral.builder().build()).build()));
			content.add(BetaContentBlockParam.ofText("My question: " + m.optString("Text")));
			b.addUserMessageOfContentBlockParams(content);
		}
		return sent;
	}
}
