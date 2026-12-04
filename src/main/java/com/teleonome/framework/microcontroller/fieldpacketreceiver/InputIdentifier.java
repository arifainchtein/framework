package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Properties;

import javax.imageio.ImageIO;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.messages.BetaBase64ImageSource;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaImageBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.BetaWebFetchTool20260209;
import com.anthropic.models.beta.messages.BetaWebSearchTool20260209;
import com.anthropic.models.beta.messages.MessageCreateParams;

/**
 * Reads the label of an input's bag or bottle (2026-12-03): for each input whose State is "Identifying"
 * (FieldInputs), sends its photos to Claude and asks what product it is - name, brand, kind, form, NPK and the other
 * nutrients, the label's rates and a technical description - then puts what it read in the input, "To Check", for
 * the farmer to correct and save. Since 2026-12-03 Claude also searches the web (the server-side web search and web
 * fetch tools) for the product's own pages - the maker's specification sheet, the full analysis, the rates for citrus
 * - since a photo rarely shows all of the label; the pages it used are kept as "Sources". At most MAX_SEARCHES
 * searches ($10 per 1,000, counted in the cost) and MAX_FETCHES pages per input.
 *
 * Like FieldRecordAnalyzer: started after each Ingest Field Packets (FieldPacketReceiverWriter), on a thread of its
 * own, with the same settings (FieldPackets/analysis.properties: provider, model, apiKeyFile; "identifyEffort",
 * default medium). Every request goes into the same request log (analysis-log.jsonl, "Kind": "Input") and the same
 * spend (AnalysisSpend). With analysis off, the input goes to "Failed" saying so, for the farmer to fill in by hand.
 */
public class InputIdentifier {

	private static final Logger logger = Logger.getLogger(InputIdentifier.class);
	private static final int MAX_SIDE = 1568;                  // Claude reads images up to this size anyway
	private static final int MAX_IMAGE_BYTES = 3_500_000;      // under the API's 5 MB once in base64
	private static Thread worker = null;
	private static final int MAX_SEARCHES = 5, MAX_FETCHES = 4;
	private static final int MAX_CONTINUATIONS = 3;           // pause_turn: the server's tool loop stopped, carry on
	private static final java.math.BigDecimal USD_PER_SEARCH = new java.math.BigDecimal("0.01");

	private static final String SYSTEM_PROMPT = String.join("\n",
			"You identify garden and farm inputs - fertilizers, soil amendments, sprays - from photos of their bag, box or",
			"bottle, for a farmer in Victoria, Australia, who grows citrus and vegetables.",
			"",
			"First read the label in the photos: the product name, the brand, the guaranteed analysis and the directions.",
			"Then search the web for that product, using the name and brand you read: find the maker's own product page or",
			"specification sheet (the Australian version of the product when there are several), and fetch it when the",
			"search result alone is not enough. Use it for what the photos do not show - the full guaranteed analysis, the",
			"rates for citrus and fruit trees, how often, and what the product is. Prefer the maker's pages and the label",
			"over shops and forums. When the web and the label disagree, the label in the photos is the product the farmer",
			"has: say so in unreadable. If you cannot find the product, say so and use the label alone.",
			"",
			"When you are done, answer with one JSON object, after any searching, with these keys (strings, \"\" when unknown):",
			"  name         the product name as on the label",
			"  brand        the maker or brand",
			"  kind         one of: Fertilizer, Soil amendment, Pest or disease control, Other",
			"  form         Solid or Liquid (granules, powder, pellets and crystals are Solid)",
			"  unit         g for a solid, ml for a liquid",
			"  npk          N-P-K as percentages, e.g. \"8-2-10\"; \"\" when it is not a fertilizer",
			"  nutrients    the guaranteed analysis, one nutrient per line with its %, e.g. \"Magnesium (Mg) 9.6%\"",
			"  label_rate   what the label says about how much to use, especially for citrus and fruit trees, and how often",
			"  description  a technical description for the farmer, 80-160 words: what it is, what it supplies, how fast it",
			"               acts, what it is used for, and cautions (e.g. burning roots, pH effect, not with other products)",
			"  confidence   high, medium or low: how sure you are of the product",
			"  unreadable   what you could not read on the label or find on the web, and any disagreement between them",
			"  sources      the web pages you used, as a list of URLs (the maker's first)");

	public static synchronized void startIfIdle(final FieldPacketSettings settings) {
		if (worker != null && worker.isAlive()) return;
		boolean any = false;
		try {
			for (JSONObject in : FieldInputs.list(settings)) if (FieldInputs.STATE_IDENTIFYING.equals(in.optString("State"))) any = true;
		} catch (Exception e) {
			logger.warn("Cannot list the inputs: " + e);
		}
		if (!any) return;
		worker = new Thread(new Runnable() {
			public void run() {
				try {
					identifyPending(settings);
				} catch (Throwable t) {
					logger.warn("Input identification stopped: " + t);
				}
			}
		}, "InputIdentifier");
		worker.setDaemon(true);
		worker.start();
	}

	private static void identifyPending(FieldPacketSettings settings) throws Exception {
		Properties p = FieldRecordAnalyzer.properties(settings);
		boolean on = "claude".equalsIgnoreCase(p.getProperty("provider", "none").trim());
		AnthropicClient client = null;
		for (JSONObject input : FieldInputs.list(settings)) {
			if (!FieldInputs.STATE_IDENTIFYING.equals(input.optString("State"))) continue;
			String id = input.getString("Input Id");
			if (!on) {
				FieldInputs.failed(settings, id, "Claude is off (Field Records, Analysis) - fill it in by hand, or turn it on and press Identify again");
				continue;
			}
			if (client == null) client = FieldRecordAnalyzer.client(p);
			JSONObject log = new JSONObject();
			log.put("At", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z").format(new Date()));
			log.put("Kind", "Input");
			log.put("Plant", "Input " + id);   // the request log's first column
			log.put("Input Id", id);
			log.put("Model Asked", p.getProperty("model", "claude-opus-5-5").trim());
			log.put("Effort", p.getProperty("identifyEffort", "medium").trim());
			long started = System.currentTimeMillis();
			long aiWork = AiActivity.start("Input", "the label of " + (input.optString("Name").isEmpty() ? "a new input" : input.optString("Name")));  // the Home page's AI banner
			try {
				JSONObject[] answer = identify(client, p, settings, input, log);
				JSONObject fields = answer[0], identification = answer[1];
				log.put("Ok", true);
				log.put("Model", identification.optString("Model"));
				log.put("Stop Reason", identification.optString("Stop Reason"));
				log.put("Usage", identification.optJSONObject("Usage"));
				log.put("Cost USD", identification.optString("Cost USD"));
				log.put("Answer", identification.optString("Text"));
				log.put("Seconds", (System.currentTimeMillis() - started) / 1000.0);
				FieldRecordAnalyzer.appendLog(settings, log);
				AnalysisSpend.addSpend(settings, "Input " + fields.optString("Name", id), identification.optString("Model"),
						new java.math.BigDecimal(identification.optString("Cost USD", "0")));
				identification.remove("Text");
				identification.remove("Usage");
				FieldInputs.identified(settings, id, fields, identification);
				logger.info("Input " + id + " identified: " + fields.optString("Name"));
			} catch (Exception e) {
				if (!log.has("Ok")) {
					log.put("Ok", false);
					log.put("Error", String.valueOf(e));
					log.put("Seconds", (System.currentTimeMillis() - started) / 1000.0);
					FieldRecordAnalyzer.appendLog(settings, log);
				}
				FieldInputs.failed(settings, id, "Claude could not read it: " + e.getMessage());
				logger.warn("Could not identify input " + id + ": " + e);
			} finally {
				AiActivity.end(aiWork);
			}
		}
	}

	// {the input's fields, the identification (Created, Model, Stop Reason, Confidence, Unreadable, Cost USD, Usage, Text)}
	private static JSONObject[] identify(AnthropicClient client, Properties p, FieldPacketSettings settings, JSONObject input, JSONObject log) throws Exception {
		String model = p.getProperty("model", "claude-opus-5-5").trim();
		List<BetaContentBlockParam> content = new ArrayList<BetaContentBlockParam>();
		JSONArray photos = input.optJSONArray("Photos");
		int sent = 0;
		for (int i = 0; photos != null && i < photos.length(); i++) {
			File f = FieldInputs.photo(settings, input.getString("Input Id"), photos.getJSONObject(i).optString("File"));
			if (f == null) continue;
			content.add(BetaContentBlockParam.ofImage(BetaImageBlockParam.builder()
					.source(BetaBase64ImageSource.builder()
							.mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG)
							.data(Base64.getEncoder().encodeToString(fit(f)))
							.build())
					.build()));
			sent++;
		}
		if (sent == 0) throw new FieldPacketException("no photo to read");
		String text = sent + (sent == 1 ? " photo" : " photos") + " of the product are attached above. What is it? Read the label, then look it up.";
		content.add(BetaContentBlockParam.ofText(text));
		log.put("Prompt", text);
		log.put("Photos Sent", sent);

		// the photos and the question, then Claude reads, searches and fetches (all server side); a pause_turn means the
		// server's tool loop stopped early - the same request with Claude's turn so far appended carries on
		List<BetaMessage> turns = new ArrayList<BetaMessage>();
		BetaMessage response;
		long in = 0, out = 0, cacheRead = 0, cacheWrite = 0, searches = 0, fetches = 0;
		java.math.BigDecimal cost = java.math.BigDecimal.ZERO;
		do {
			MessageCreateParams.Builder b = MessageCreateParams.builder()
					.model(model)
					.maxTokens(16000L)
					.system(SYSTEM_PROMPT)
					.thinking(BetaThinkingConfigAdaptive.builder().build())
					.outputConfig(BetaOutputConfig.builder().effort(FieldRecordAnalyzer.effort(p.getProperty("identifyEffort", "medium"))).build())
					.addTool(BetaWebSearchTool20260209.builder().maxUses((long) MAX_SEARCHES).build())
					.addTool(BetaWebFetchTool20260209.builder().maxUses((long) MAX_FETCHES).build())
					.addBeta("server-side-fallback-2026-07-01")
					.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
					.addUserMessageOfContentBlockParams(content);
			for (BetaMessage t : turns) b.addMessage(t);
			response = client.beta().messages().create(b.build());
			turns.add(response);
			long ti = response.usage().inputTokens(), to = response.usage().outputTokens();
			long tr = response.usage().cacheReadInputTokens().orElse(0L), tw = response.usage().cacheCreationInputTokens().orElse(0L);
			in += ti;
			out += to;
			cacheRead += tr;
			cacheWrite += tw;
			cost = cost.add(AnalysisSpend.cost(response.model().toString(), model, ti, to, tr, tw));
			if (response.usage().serverToolUse().isPresent()) {
				searches += response.usage().serverToolUse().get().webSearchRequests();
				fetches += response.usage().serverToolUse().get().webFetchRequests();
			}
		} while (response.stopReason().isPresent() && response.stopReason().get().equals(BetaStopReason.PAUSE_TURN) && turns.size() <= MAX_CONTINUATIONS);
		cost = cost.add(USD_PER_SEARCH.multiply(java.math.BigDecimal.valueOf(searches)));
		log.put("Searches", searches);
		log.put("Pages Fetched", fetches);

		// the answer is the text after Claude's last search or fetch
		StringBuilder answer = new StringBuilder();
		response.content().forEach(block -> {
			if (block.isText()) answer.append(block.text().get().text());
			else if (!block.isThinking() && !block.isRedactedThinking()) answer.setLength(0);
		});

		JSONObject identification = new JSONObject();
		identification.put("Created", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z").format(new Date()));
		identification.put("Model", response.model().toString());
		identification.put("Stop Reason", response.stopReason().map(Object::toString).orElse(""));
		identification.put("Photos Sent", sent);
		identification.put("Searches", searches);
		identification.put("Text", answer.toString().trim());
		identification.put("Usage", new JSONObject().put("Input Tokens", in).put("Output Tokens", out).put("Cache Read Tokens", cacheRead).put("Cache Write Tokens", cacheWrite)
				.put("Web Searches", searches).put("Web Fetches", fetches));
		identification.put("Cost USD", cost.toPlainString());

		JSONObject j = parse(answer.toString());
		identification.put("Confidence", j.optString("confidence"));
		identification.put("Unreadable", j.optString("unreadable"));
		JSONArray sources = new JSONArray();
		JSONArray given = j.optJSONArray("sources");
		for (int k = 0; given != null && k < given.length() && k < 8; k++) {
			String url = given.optString(k).trim();
			if (url.matches("https?://\\S{4,500}")) sources.put(url);
		}
		identification.put("Sources", sources);
		JSONObject fields = new JSONObject();
		fields.put("Name", j.optString("name"));
		fields.put("Brand", j.optString("brand"));
		fields.put("Kind", j.optString("kind"));
		fields.put("Form", j.optString("form"));
		fields.put("Unit", j.optString("unit"));
		fields.put("NPK", j.optString("npk"));
		fields.put("Nutrients", lines(j.opt("nutrients")));
		fields.put("Label Rate", j.optString("label_rate"));
		fields.put("Description", j.optString("description"));
		return new JSONObject[] { fields, identification };
	}

	// The JSON object in the answer (it may come in a ```json fence, or with words around it).
	static JSONObject parse(String answer) throws FieldPacketException {
		int a = answer.indexOf('{'), b = answer.lastIndexOf('}');
		if (a < 0 || b <= a) throw new FieldPacketException("the answer had no JSON: " + abbreviate(answer));
		try {
			return new JSONObject(answer.substring(a, b + 1));
		} catch (Exception e) {
			throw new FieldPacketException("the answer's JSON could not be read: " + abbreviate(answer));
		}
	}

	// nutrients may come as a list or as text
	private static String lines(Object o) {
		if (o instanceof JSONArray) {
			StringBuilder sb = new StringBuilder();
			for (int i = 0; i < ((JSONArray) o).length(); i++) sb.append(i > 0 ? "\n" : "").append(((JSONArray) o).optString(i));
			return sb.toString();
		}
		return o == null ? "" : String.valueOf(o);
	}

	private static String abbreviate(String s) {
		s = s.trim();
		return s.length() > 200 ? s.substring(0, 200) + "..." : s;
	}

	// The photo as sent, or smaller when it is bigger than Claude needs (the pages shrink photos already; this is for others).
	private static byte[] fit(File f) throws Exception {
		byte[] bytes = Files.readAllBytes(f.toPath());
		BufferedImage source = ImageIO.read(f);
		if (source == null) throw new FieldPacketException(f.getName() + " is not an image that can be read");
		if (bytes.length <= MAX_IMAGE_BYTES && Math.max(source.getWidth(), source.getHeight()) <= MAX_SIDE) return bytes;
		double scale = Math.min(1.0, MAX_SIDE / (double) Math.max(source.getWidth(), source.getHeight()));
		int w = Math.max(1, (int) Math.round(source.getWidth() * scale)), h = Math.max(1, (int) Math.round(source.getHeight() * scale));
		BufferedImage small = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = small.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.drawImage(source, 0, 0, w, h, null);
		g.dispose();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(small, "jpg", out);
		return out.toByteArray();
	}
}
