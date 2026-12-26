package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.time.LocalDate;
import java.util.List;
import java.util.Properties;

import org.apache.log4j.Logger;
import org.json.JSONObject;

import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.MessageCreateParams;

/**
 * Asks Claude for the week's irrigation (2026-12-27, IrrigationSchedule): POST /fieldirrigation/start {"Note"}
 * (FieldPacketListener) -> start(), which answers at once and asks on a thread of its own; the Today page polls GET
 * /fieldrecords/irrigation.json. No code, like the chats: one request at a time and MAX_RUNS_PER_DAY bound the spending.
 * Model, effort and key from analysis.properties; logged in analysis-log.jsonl and counted in AnalysisSpend.
 */
public class IrrigationPlanner {

	private static final Logger logger = Logger.getLogger(IrrigationPlanner.class);

	static final String SYSTEM_PROMPT = String.join("\n",
			"You are a horticulturist helping a farmer in Victoria, Australia (southern hemisphere) decide when to irrigate.",
			"He waters by hand, a whole area at a time. Each request carries the rain of the past two weeks, the forecast, and for",
			"each area its plants with their soil readings and waterings. Say on which of the coming days to irrigate each area,",
			"and how many litres to give EACH plant or bed that day.",
			"",
			"How to decide:",
			"- His present rule (every so many days) knows nothing of the soil or the weather. It is what you are replacing, so",
			"  never recommend a watering only because the rule is due.",
			"- Start from how wet the soil is now: the rain since the last watering, the newest readings and how they have moved,",
			"  how hot, dry and windy it has been since, and what he says he saw or felt.",
			"- Then follow the soil through the forecast. A hot, dry, windy day takes far more water than a cool one. Before",
			"  extreme heat, water early that morning or the evening before if the soil will not carry the plants through. After a",
			"  cool change, or rain that is likely and large enough to matter, wait.",
			"- Consider what is planted: hops in full growth drink a lot; citrus and pears dislike soil that stays wet; kiwi vines",
			"  suffer quickly in hot wind. With no size recorded, take the litres he has been giving as the guide.",
			"",
			"About the probe: a cheap 7-in-1 soil probe. Its moisture % is good for comparing one visit with another, not as a",
			"true amount, and every soil has its own scale: readings taken soon after heavy rain or a soaking show what wet reads",
			"like here, and the lowest readings show dry. Judge by that range, not by textbook percentages. Ignore a reading that",
			"does not fit the others.",
			"",
			"Be honest about what you do not know. The forecast covers about 5 days and its last day may be only a few night",
			"hours: never read those as the day's high. For days without a forecast, say in the reason that it is provisional.",
			"If a quick check in the field (a finger 10 cm down, one probe reading) should decide it, say so in check.",
			"",
			"Answer with one JSON object and nothing else:",
			"{\"analysis\": \"your analysis for the farmer, 120 to 250 plain words in short paragraphs separated by \\n\\n, no markdown:",
			"   how wet the soil is now and what shows it, what the coming weather will do to it, how the areas differ, and what that",
			"   means for watering; quote the rain, readings, dates and temperatures that decided it\",",
			" \"summary\": \"2 to 4 plain sentences: what to do this week and the main reason\",",
			" \"areas\": [{\"area\": \"its name exactly as given\",",
			"   \"irrigate\": [{\"date\": \"yyyy-MM-dd\", \"litres\": litres for each plant, a number, \"why\": \"a few words, and morning or evening\"}],",
			"   \"why\": \"1 to 3 sentences quoting the rain, readings and forecast that decided it\",",
			"   \"check\": \"what to check first and what would change the plan; name any plant that needs something different\"}],",
			" \"cautions\": [\"anything doubtful or missing in the data that matters\"]}",
			"Include every area. List only the days to irrigate, from the days given; an empty list means none this week.");

	public static JSONObject start(final FieldPacketSettings s, String text) throws Exception {
		final String note = text == null ? "" : text.trim();
		if (note.length() > IrrigationSchedule.MAX_NOTE_CHARS) return error("That note is too long - " + IrrigationSchedule.MAX_NOTE_CHARS + " characters at most.");
		final Properties p = FieldRecordAnalyzer.properties(s);
		if (!"claude".equalsIgnoreCase(p.getProperty("provider", "none").trim())) return error("Claude is off - turn it on in Field Records > Analysis.");
		String why = IrrigationSchedule.begin(s);
		if (why != null) return error(why);
		Thread t = new Thread(() -> {
			JSONObject schedule = null;
			String failure = null;
			try {
				schedule = plan(s, p, note);
			} catch (Throwable e) {
				failure = String.valueOf(e.getMessage() == null ? e : e.getMessage());
				logger.warn("The irrigation schedule could not be made: " + e);
			} finally {
				try {
					IrrigationSchedule.finish(s, schedule, failure);
				} catch (Exception e) {
					logger.warn("Cannot write the irrigation schedule: " + e);
				}
			}
		}, "IrrigationPlanner");
		t.setDaemon(true);
		t.start();
		return new JSONObject().put("Status", "Thinking");
	}

	private static JSONObject error(String why) {
		return new JSONObject().put("Status", "Error").put("Reason", why);
	}

	private static JSONObject plan(FieldPacketSettings s, Properties p, String note) throws Exception {
		List<String> dates = IrrigationSchedule.dates(LocalDate.now());
		String created = FieldSubjects.now(), context = IrrigationSchedule.context(s, note);
		long createdMs = System.currentTimeMillis();
		String model = p.getProperty("model", "claude-opus-5-5").trim(), effort = p.getProperty("effort", "high").trim();
		JSONObject log = new JSONObject().put("At", created).put("Kind", "Irrigation").put("Plant", "Irrigation schedule")
				.put("Model Asked", model).put("Effort", effort).put("Prompt", context).put("Photos Sent", 0);
		long aiWork = AiActivity.start("Irrigation", "the week's irrigation");   // the Home page's AI banner
		try {
			BetaMessage response = FieldRecordAnalyzer.client(p).beta().messages().create(MessageCreateParams.builder()
					.model(model)
					.maxTokens(16000L)
					.system(SYSTEM_PROMPT)
					.thinking(BetaThinkingConfigAdaptive.builder().build())
					.outputConfig(BetaOutputConfig.builder().effort(FieldRecordAnalyzer.effort(effort)).build())
					.addBeta("server-side-fallback-2026-07-01")
					.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
					.addUserMessage(context)
					.build());
			StringBuilder text = new StringBuilder();
			response.content().forEach(block -> block.text().ifPresent(t -> text.append(t.text())));
			long in = response.usage().inputTokens(), out = response.usage().outputTokens();
			long cacheRead = response.usage().cacheReadInputTokens().orElse(0L), cacheWrite = response.usage().cacheCreationInputTokens().orElse(0L);
			String answered = response.model().toString();
			String cost = AnalysisSpend.cost(answered, model, in, out, cacheRead, cacheWrite).toPlainString();
			log.put("Model", answered).put("Stop Reason", response.stopReason().map(Object::toString).orElse("")).put("Cost USD", cost).put("Answer", text.toString().trim())
					.put("Usage", new JSONObject().put("Input Tokens", in).put("Output Tokens", out).put("Cache Read Tokens", cacheRead).put("Cache Write Tokens", cacheWrite));
			// the spend first: the answer was paid for even if it cannot be read
			AnalysisSpend.addSpend(s, "Irrigation schedule", answered, new java.math.BigDecimal(cost));
			JSONObject schedule = IrrigationSchedule.checked(InputIdentifier.parse(text.toString()), FieldSubjects.areas(s), dates);
			log.put("Ok", true);
			return schedule.put("Created", created).put("Created Ms", createdMs).put("Model", answered).put("Cost USD", cost).put("Note", note).put("Context", context);
		} catch (Throwable e) {
			log.put("Ok", false).put("Error", String.valueOf(e));
			throw e;
		} finally {
			AiActivity.end(aiWork);
			log.put("Seconds", (System.currentTimeMillis() - createdMs) / 1000.0);
			FieldRecordAnalyzer.appendLog(s, log);
		}
	}
}
