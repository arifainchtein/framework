package com.teleonome.framework.microcontroller.digitalstablespublisher;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.utils.Utils;

/**
 * Sends this Teleonome's Home page tabs to devices.digitalstables.com (2026-12-03), so the farm's page there shows
 * the same tabs, read-only: they are made and changed only here ("+ New tab" on the Home page), and the farm page is
 * their replica. Works like {@link WaterNetworksSync}.
 * <p>
 * A tab is a Human Interface page (teleonomewebapp HomePagePillsTeleonomeHost.js writes it):
 * <pre>
 *   Human Interface Control Parameters:&lt;Tab&gt;  Page Title, Page Position, Home Page Pill true, DeneChainPointer -&gt; &lt;Tab&gt; Page
 *   &lt;Tab&gt; Page                                one panel, style "Telepathon Values Panel", Panel DeneChain Pointer -&gt; &lt;Tab&gt;
 *   &lt;Tab&gt;                                     one "Panel Value" dene per tile
 *   &lt;Tab&gt; Conditions                          one "Panel Condition" dene per colour rule
 * </pre>
 * They are sent the way deviceviews-tabs.js draws them, the same as the farm page's tabs were kept:
 * [{"id", "name", "position", "items": [{"type": "word"|"level"|"forecast", ..., "alerts": [{op, value, color}]}]}]
 * (this is dsReadPillTabs / dsItemFromDene of HomePagePillsTeleonomeHost.js, in Java).
 * A tab shown in a Field Records area (2026-12-31, "Area Name" on its page) has its "area" on each item: devicesheart
 * stores the items as they come, so its table needs no new column; the farm page's server lifts it back to the tab.
 * <p>
 * All of them in one message on devices/&lt;login&gt;/hometabs, when they differ from what devicesheart last
 * acknowledged (a hash), and after every reconnect (also when a sent set was not acknowledged within 5 minutes;
 * deleting DigitalStablesHomeTabs.info sends them again too). The answer comes on
 * devices/&lt;login&gt;/ack as {"homeTabsHash", "outcome"}. No tabs at all is sent too, so a tab deleted here goes there.
 */
public class HomeTabsSync {

	public static final String STATE_FILE = "DigitalStablesHomeTabs.info";
	public static final String TOPIC_LEAF = "hometabs";
	static final String CONTROL_PARAMETERS = "Human Interface Control Parameters";
	static final String VALUES_PANEL_STYLE = "Telepathon Values Panel";
	private static final long RESEND_UNACKED_MS = 5 * 60 * 1000L;
	private static final Pattern EXPRESSION = Pattern.compile("^\\s*Value\\s*(<=|>=|<|>)\\s*(-?\\d+(?:\\.\\d+)?)\\s*$");
	private static final Logger logger = Logger.getLogger(HomeTabsSync.class);
	static volatile String lastError = "";

	private HomeTabsSync() {
	}

	/** The message to send now, or null when Digital Stables already has these tabs. */
	public static JSONObject due(DenomeManager aDenomeManager, boolean justConnected) {
		lastError = "";
		try {
			JSONArray tabs = tabs(aDenomeManager.getHumanInterfaceNucleus());
			String hash = WaterNetworksSync.hash(tabs.toString());
			JSONObject state = readState();
			boolean acked = hash.equals(state.optString("Acked Hash", ""));
			boolean sentRecently = hash.equals(state.optString("Sent Hash", "")) && System.currentTimeMillis() - state.optLong("Sent At", 0) < RESEND_UNACKED_MS;
			if (!justConnected && (acked || sentRecently)) return null;
			JSONObject message = new JSONObject();
			message.put("teleonome", aDenomeManager.getDenomeName());
			message.put("sentAt", System.currentTimeMillis());
			message.put("homeTabsHash", hash);
			message.put("tabs", tabs);
			return message;
		} catch (Exception e) {
			lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
			logger.warn("home tabs: could not prepare them for DigitalStables: " + Utils.getStringException(e));
			return null;
		}
	}

	/** Called once the message went to the broker. */
	public static void sent(JSONObject message) {
		JSONObject state = readState();
		state.put("Sent Hash", message.getString("homeTabsHash"));
		state.put("Sent At", message.getLong("sentAt"));
		JSONArray names = new JSONArray();
		JSONArray tabs = message.getJSONArray("tabs");
		for (int i = 0; i < tabs.length(); i++) names.put(tabs.getJSONObject(i).optString("name"));
		state.put("Sent Tabs", names);
		writeState(state);
	}

	/** devicesheart's answer; true when it was about the tabs. */
	public static boolean onAck(JSONObject ack) {
		if (!ack.has("homeTabsHash")) return false;
		JSONObject state = readState();
		String outcome = ack.optString("outcome", "");
		state.put("Outcome", outcome);
		state.put("Answered At", System.currentTimeMillis());
		if (outcome.equals("stored")) {
			state.put("Acked Hash", ack.getString("homeTabsHash"));
			state.put("Acked At", System.currentTimeMillis());
		} else {
			logger.warn("DigitalStables refused the home tabs: " + outcome);
		}
		writeState(state);
		return true;
	}

	// ---- the Denome's pages, as deviceviews tabs ----

	static JSONArray tabs(JSONObject humanInterface) {
		if (humanInterface == null) throw new IllegalStateException("the Denome has no Human Interface nucleus loaded");
		JSONArray chains = humanInterface.optJSONArray("DeneChains");
		List<JSONObject> list = new ArrayList<JSONObject>();
		JSONObject cp = chain(chains, CONTROL_PARAMETERS);
		JSONArray pages = cp == null ? null : cp.optJSONArray("Denes");
		for (int i = 0; pages != null && i < pages.length(); i++) {
			JSONObject page = pages.getJSONObject(i);
			if (!Boolean.TRUE.equals(word(page, "Home Page Pill"))) continue;
			JSONArray items = new JSONArray();
			JSONObject pageChain = byPointer(chains, word(page, "DeneChainPointer"));
			JSONArray panels = pageChain == null ? null : pageChain.optJSONArray("Denes");
			for (int p = 0; panels != null && p < panels.length(); p++) {
				JSONObject panel = panels.getJSONObject(p);
				if (!VALUES_PANEL_STYLE.equals(wordOfType(panel, "Panel Visualization Style"))) continue;
				JSONObject valuesChain = byPointer(chains, wordOfType(panel, "Panel DeneChain Pointer"));
				List<JSONObject> values = new ArrayList<JSONObject>();
				JSONArray vd = valuesChain == null ? null : valuesChain.optJSONArray("Denes");
				for (int v = 0; vd != null && v < vd.length(); v++) {
					if ("Panel Value".equals(vd.getJSONObject(v).optString("Dene Type"))) values.add(vd.getJSONObject(v));
				}
				values.sort((a, b) -> Double.compare(number(word(a, "Panel In Panel Position")), number(word(b, "Panel In Panel Position"))));
				for (JSONObject v : values) {
					JSONObject item = item(chains, v);
					if (item != null) items.put(item);
				}
			}
			Object area = word(page, "Area Name");
			if (area != null && !area.toString().isEmpty()) for (int i2 = 0; i2 < items.length(); i2++) items.getJSONObject(i2).put("area", area.toString());
			Object title = word(page, "Page Title");
			JSONObject tab = new JSONObject();
			tab.put("id", page.optString("Name"));
			tab.put("name", title == null || title.toString().isEmpty() ? page.optString("Name") : title.toString());
			tab.put("position", number(word(page, "Page Position")));
			tab.put("items", items);
			list.add(tab);
		}
		list.sort((a, b) -> Double.compare(a.getDouble("position"), b.getDouble("position")));
		JSONArray out = new JSONArray();
		for (JSONObject t : list) out.put(t);
		return out;
	}

	static JSONObject item(JSONArray chains, JSONObject v) {
		Object type = word(v, "Panel Value Type"), labelWord = word(v, "Label");
		String[] source = parts(word(v, "Panel Data Source Pointer"));
		String label = labelWord != null ? labelWord.toString() : (word(v, "Display Name") == null ? "" : word(v, "Display Name").toString());
		JSONObject item = null;
		if ("DeneWord".equals(type) && source.length == 5) {
			item = new JSONObject().put("type", "word").put("telepathon", source[2]).put("dene", source[3]).put("word", source[4])
					.put("label", label).put("charts", Boolean.TRUE.equals(word(v, "Show Charts")));
		} else if ("Level Colour".equals(type) && source.length >= 3) {
			Object tank = word(v, "Level Tank");
			item = new JSONObject().put("type", "level").put("telepathon", source[2]).put("tank", tank == null ? "" : tank.toString()).put("label", label);
		} else if ("Weather Forecast".equals(type)) {
			Object what = word(v, "Forecast What"), day = word(v, "Forecast Day"), hour = word(v, "Forecast Hour");
			item = new JSONObject().put("type", "forecast").put("what", what == null ? "temp" : what.toString()).put("day", day == null ? 0 : day).put("label", label);
			if (hour != null) item.put("hour", hour);
		}
		if (item == null) return null;
		List<JSONObject> alerts = new ArrayList<JSONObject>();
		JSONArray words = v.optJSONArray("DeneWords");
		for (int w = 0; words != null && w < words.length(); w++) {
			JSONObject dw = words.getJSONObject(w);
			if (!"Panel Condition Pointer".equals(dw.optString("DeneWord Type"))) continue;
			String[] p = parts(dw.opt("Value"));
			JSONObject cond = p.length == 4 ? dene(chain(chains, p[2]), p[3]) : null;
			Object expr = cond == null ? null : word(cond, "Expression");
			Matcher m = expr == null ? null : EXPRESSION.matcher(expr.toString());
			if (m == null || !m.matches()) continue;
			Object color = word(cond, "Panel Color");
			alerts.add(new JSONObject().put("op", m.group(1)).put("value", Double.parseDouble(m.group(2)))
					.put("color", color == null ? "red" : color.toString()).put("position", number(word(cond, "Condition Position"))));
		}
		alerts.sort((a, b) -> Double.compare(a.getDouble("position"), b.getDouble("position")));
		if (!alerts.isEmpty()) {
			JSONArray a = new JSONArray();
			for (JSONObject x : alerts) {
				x.remove("position");
				a.put(x);
			}
			item.put("alerts", a);
		}
		return item;
	}

	static JSONObject chain(JSONArray chains, String name) {
		for (int i = 0; chains != null && i < chains.length(); i++) {
			if (name.equals(chains.getJSONObject(i).optString("Name"))) return chains.getJSONObject(i);
		}
		return null;
	}

	static JSONObject dene(JSONObject chain, String name) {
		JSONArray denes = chain == null ? null : chain.optJSONArray("Denes");
		for (int i = 0; denes != null && i < denes.length(); i++) {
			if (name.equals(denes.getJSONObject(i).optString("Name"))) return denes.getJSONObject(i);
		}
		return null;
	}

	// "@Annabelle:Human Interface:Greenhouse Page" -> that chain of this nucleus
	static JSONObject byPointer(JSONArray chains, Object pointer) {
		String[] p = parts(pointer);
		return p.length == 3 ? chain(chains, p[2]) : null;
	}

	static Object word(JSONObject dene, String name) {
		JSONArray words = dene == null ? null : dene.optJSONArray("DeneWords");
		for (int i = 0; words != null && i < words.length(); i++) {
			if (name.equals(words.getJSONObject(i).optString("Name"))) return words.getJSONObject(i).opt("Value");
		}
		return null;
	}

	static Object wordOfType(JSONObject dene, String type) {
		JSONArray words = dene == null ? null : dene.optJSONArray("DeneWords");
		for (int i = 0; words != null && i < words.length(); i++) {
			if (type.equals(words.getJSONObject(i).optString("DeneWord Type"))) return words.getJSONObject(i).opt("Value");
		}
		return null;
	}

	static String[] parts(Object pointer) {
		if (!(pointer instanceof String) || !((String) pointer).startsWith("@")) return new String[0];
		return ((String) pointer).substring(1).split(":");
	}

	static double number(Object o) {
		if (o instanceof Number) return ((Number) o).doubleValue();
		try {
			return o == null ? 0 : Double.parseDouble(o.toString());
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	static File stateFile() {
		return new File(Utils.getLocalDirectory() + STATE_FILE);
	}

	static JSONObject readState() {
		try {
			File f = stateFile();
			if (f.isFile()) return new JSONObject(FileUtils.readFileToString(f, StandardCharsets.UTF_8));
		} catch (Exception e) {
			logger.warn("home tabs: unreadable " + STATE_FILE + ", starting again: " + e.getMessage());
		}
		return new JSONObject();
	}

	static void writeState(JSONObject state) {
		try {
			FileUtils.writeStringToFile(stateFile(), state.toString(4), StandardCharsets.UTF_8);
		} catch (Exception e) {
			logger.warn("home tabs: could not write " + STATE_FILE + ": " + e.getMessage());
		}
	}
}
