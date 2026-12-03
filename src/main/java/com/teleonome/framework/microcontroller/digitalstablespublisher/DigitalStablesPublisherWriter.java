package com.teleonome.framework.microcontroller.digitalstablespublisher;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import org.apache.log4j.Logger;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.hypothalamus.Hypothalamus;
import com.teleonome.framework.utils.Utils;

/**
 * Sends the readings in devices_outbox to devicesheart on devices.digitalstables.com over MQTT
 * (DevicesDigitalStables design doc §16). Wired like the SFTP publisher: an action at Execution Point
 * Post Pulse queues the command "Publish To DigitalStables", the asynchronous cycle runs the mutation
 * of that name, and its action writes the command here. write() sends what is due under a deadline
 * and the reader answers with the result.
 *
 * The MQTT connection lives in this object and stays open between pulses (the Hypothalamus closes the
 * writer after every command, so close() keeps it). Acks arrive on devices/<login>/ack at any time and
 * mark their row acked; a row not acked is sent again at a later pulse.
 *
 * The login, Annabelle's serial number and the password are in the settings file named in the Denome
 * (DigitalStables Settings File), written by the factory at Send To DS (set-devicesheart-settings), so the
 * Denome is the same for every Annabelle and the password never travels in pulses. It is never logged.
 * When the factory writes the file again, the next pulse reconnects with what is in it.
 */
public class DigitalStablesPublisherWriter extends BufferedWriter {

	public static final String COMMAND_PUBLISH = "Publish To DigitalStables";
	private static final long PUBLISH_DEADLINE_MS = 20000;
	private static final int ROWS_PER_PULSE = 200;
	private static final int CONNECT_TIMEOUT_SECONDS = 10;
	private static final int KEEP_ALIVE_SECONDS = 60;
	// a publish the broker refuses gets no PUBACK; without this Paho waits for ever
	private static final long SEND_TIMEOUT_MS = 10000;
	private static final long PRUNE_EVERY_MS = 60 * 60 * 1000L;

	private final Logger logger = Logger.getLogger(getClass());
	private final DenomeManager aDenomeManager;
	// for the water network alerts' Emergency Channel banner on Annabelle's own page (2026-11-20)
	private final Hypothalamus hypothalamus;
	private boolean uploadEnabled = false;
	private String server = "";
	private String settingsFile = "";
	// from the settings file, read at every connect
	private String login = "";
	private String annabelleSerialNumber = "";
	private long settingsFileModified = 0;
	private MqttClient client = null;
	private volatile String publishingResults = "";
	private long lastPrune = 0;
	// a new connection: send the water networks again, whatever was acknowledged before
	private boolean justConnected = false;
	private boolean justConnectedForTabs = false;   // the Home page tabs go again after a reconnect (HomeTabsSync)

	public DigitalStablesPublisherWriter(Writer out, JSONArray configParams, DenomeManager d, Hypothalamus h) {
		super(out);
		aDenomeManager = d;
		hypothalamus = h;
		for (int i = 0; i < configParams.length(); i++) {
			try {
				JSONObject dene = configParams.getJSONObject(i);
				String deneName = dene.getString(TeleonomeConstants.DENEWORD_NAME_ATTRIBUTE);
				Object value = aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(dene, deneName, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
				if (value == null) continue;
				if (deneName.equals(DevicesOutbox.UPLOAD_DENEWORD)) {
					uploadEnabled = Boolean.parseBoolean(value.toString().trim());
				} else if (deneName.equals("DigitalStables Server")) {
					server = value.toString().trim();
				} else if (deneName.equals("DigitalStables Settings File")) {
					settingsFile = value.toString().trim();
				}
			} catch (JSONException e) {
				logger.warn(Utils.getStringException(e));
			}
		}
		logger.warn("DigitalStables publisher: upload=" + uploadEnabled + " server=" + server + " settingsFile=" + settingsFile);
	}

	public String getPublishingResults() {
		return publishingResults;
	}

	@Override
	public void write(String command, int off, int len) throws IOException {
		publishingResults = "";
		if (!command.equals(COMMAND_PUBLISH)) {
			publishingResults = "Ok";
			return;
		}
		if (!uploadEnabled) {
			publishingResults = "Ok-Upload off";
			return;
		}
		long deadline = System.currentTimeMillis() + PUBLISH_DEADLINE_MS;
		int sent = 0;
		try {
			// the water network checks (2026-11-20), before connecting, so an alert reaches Annabelle's own page even
			// with the internet down; what devices has not acknowledged goes to devicesheart below (it sends it on to the
			// farmer's phones and email)
			for (WaterNetworkWatch.Alert alert : WaterNetworkWatch.check(aDenomeManager)) {
				if (hypothalamus != null) {
					try {
						hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_EMERGENCY_CHANNEL, new JSONObject().put("Sender", (alert.key.startsWith(DeviceEmergencyCodes.KEY_PREFIX) ? "" : "Water network ") + alert.network)
								.put("Message", (alert.state.equals("cleared") ? "" : alert.title + ": ") + alert.message).put("TimestampMillis", System.currentTimeMillis()).toString());
					} catch (Exception e) {
						logger.warn("water network alert not shown on Annabelle's page: " + e.getMessage());
					}
				}
				logger.warn("emergency channel " + alert.state + ": " + alert.title);
			}
			// the factory wrote new settings (Send To DS again): reconnect with them
			if (client != null && new File(settingsFile).lastModified() != settingsFileModified) disconnectQuietly();
			ensureConnected();
			List<DevicesOutbox.Row> rows = DevicesOutbox.due(ROWS_PER_PULSE);
			String topic = "devices/" + login + "/reading";
			for (DevicesOutbox.Row row : rows) {
				if (System.currentTimeMillis() > deadline) break;
				JSONObject message = new JSONObject(row.reading.toString());
				JSONObject relay = new JSONObject();
				relay.put("outboxId", row.id);
				relay.put("teleonome", aDenomeManager.getDenomeName());
				relay.put("annabelleSerial", annabelleSerialNumber);
				relay.put("receivedAt", row.createdMillis);
				message.put("relay", relay);
				MqttMessage mqttMessage = new MqttMessage(message.toString().getBytes(StandardCharsets.UTF_8));
				mqttMessage.setQos(1);
				client.publish(topic, mqttMessage);
				DevicesOutbox.markSent(row.id);
				sent++;
			}
			// the water networks (2026-11-20): when they changed, after a reconnect, or when a person asked
			String networksSent = "";
			JSONObject networks = WaterNetworksSync.due(aDenomeManager, justConnected);
			if (networks != null && System.currentTimeMillis() < deadline) {
				MqttMessage networksMessage = new MqttMessage(networks.toString().getBytes(StandardCharsets.UTF_8));
				networksMessage.setQos(1);
				client.publish("devices/" + login + "/" + WaterNetworksSync.TOPIC_LEAF, networksMessage);
				WaterNetworksSync.sent(networks);
				justConnected = false;
				networksSent = "#waterNetworks=" + networks.getJSONArray("networks").length();
				logger.info("DigitalStables: sent " + networks.getJSONArray("networks").length() + " water networks");
			} else if (networks == null) {
				if (!WaterNetworksSync.lastError.isEmpty()) networksSent = "#waterNetworksError=" + WaterNetworksSync.lastError;
				else justConnected = false;
			}
			// the Home page tabs (2026-12-03): the farm page shows them read-only, made only here
			JSONObject homeTabs = System.currentTimeMillis() < deadline ? HomeTabsSync.due(aDenomeManager, justConnectedForTabs) : null;
			if (homeTabs != null) {
				MqttMessage tabsMessage = new MqttMessage(homeTabs.toString().getBytes(StandardCharsets.UTF_8));
				tabsMessage.setQos(1);
				client.publish("devices/" + login + "/" + HomeTabsSync.TOPIC_LEAF, tabsMessage);
				HomeTabsSync.sent(homeTabs);
				justConnectedForTabs = false;
				networksSent += "#homeTabs=" + homeTabs.getJSONArray("tabs").length();
				logger.info("DigitalStables: sent " + homeTabs.getJSONArray("tabs").length() + " home page tabs");
			} else if (HomeTabsSync.lastError.isEmpty()) {
				justConnectedForTabs = false;
			} else {
				networksSent += "#homeTabsError=" + HomeTabsSync.lastError;
			}
			// the Field Records (2026-12-02): areas, plants and beds, visits, analyses and shrunk photos, item by item
			List<JSONObject> fieldItems = System.currentTimeMillis() < deadline
					? FieldRecordsSync.due(aDenomeManager.getDenomeName(), FieldRecordsSync.MESSAGES_PER_PULSE) : new java.util.ArrayList<JSONObject>();
			int fieldSent = 0;
			for (JSONObject item : fieldItems) {
				if (System.currentTimeMillis() > deadline) break;
				MqttMessage itemMessage = new MqttMessage(item.toString().getBytes(StandardCharsets.UTF_8));
				itemMessage.setQos(1);
				client.publish("devices/" + login + "/" + FieldRecordsSync.TOPIC_LEAF, itemMessage);
				FieldRecordsSync.sent(item);
				fieldSent++;
			}
			if (fieldSent > 0) {
				networksSent += "#fieldRecords=" + fieldSent;
				logger.info("DigitalStables: sent " + fieldSent + " field record items");
			}
			if (!FieldRecordsSync.lastError.isEmpty()) networksSent += "#fieldRecordsError=" + FieldRecordsSync.lastError;
			JSONArray alertsDue = WaterNetworkWatch.outbox();
			for (int i = 0; i < alertsDue.length() && System.currentTimeMillis() < deadline; i++) {
				MqttMessage alertMessage = new MqttMessage(alertsDue.getJSONObject(i).toString().getBytes(StandardCharsets.UTF_8));
				alertMessage.setQos(1);
				client.publish("devices/" + login + "/alert", alertMessage);
			}
			if (alertsDue.length() > 0) networksSent += "#alerts=" + alertsDue.length();
			pruneNowAndThen();
			JSONObject status = DevicesOutbox.status();
			publishingResults = "Ok-Published " + sent + "#pending=" + status.getLong("pending") + "#oldestPendingSeconds=" + status.getLong("oldestPendingSeconds") + networksSent;
			if (sent > 0) logger.info("DigitalStables: " + publishingResults);
		} catch (Exception e) {
			// "Failure", like the SFTP publisher; the rows stay and go at a later pulse
			publishingResults = "Failure-Publish To DigitalStables#sent=" + sent + "#" + e.getClass().getSimpleName() + ": " + e.getMessage();
			logger.warn("DigitalStables publish failed after " + sent + " sent: " + e.getClass().getSimpleName() + ": " + e.getMessage());
			if (client != null && !client.isConnected()) disconnectQuietly();
		}
	}

	private synchronized void ensureConnected() throws MqttException, IOException {
		if (client != null && client.isConnected()) return;
		disconnectQuietly();
		MqttConnectOptions options = new MqttConnectOptions();
		char[] password = readSettings();
		options.setUserName(login);
		options.setPassword(password);
		options.setCleanSession(true);
		options.setConnectionTimeout(CONNECT_TIMEOUT_SECONDS);
		options.setKeepAliveInterval(KEEP_ALIVE_SECONDS);
		options.setAutomaticReconnect(false);  // reconnected here at the next pulse, with the subscription
		// devicesheart wants the client id to be the login name
		client = new MqttClient(server, login, new MemoryPersistence());
		client.setTimeToWait(SEND_TIMEOUT_MS);
		client.connect(options);
		client.subscribe("devices/" + login + "/ack", 1, (topic, message) -> onAck(new String(message.getPayload(), StandardCharsets.UTF_8)));
		justConnected = true;
		justConnectedForTabs = true;
		logger.warn("DigitalStables: connected to " + server + " as " + login + " for Annabelle " + annabelleSerialNumber);
	}

	// {"outboxId", "serialnumber", "secondsTime", "outcome"}; every outcome that comes back is final
	private void onAck(String payload) {
		try {
			JSONObject ack = new JSONObject(payload);
			if (WaterNetworksSync.onAck(ack)) return;
			if (HomeTabsSync.onAck(ack)) return;
			if (FieldRecordsSync.onAck(ack)) return;
			if (WaterNetworkWatch.onAck(ack)) return;
			if (!ack.has("outboxId")) return;
			String outcome = ack.optString("outcome", "");
			DevicesOutbox.markAcked(ack.getLong("outboxId"), outcome);
			if (!outcome.equals("stored") && !outcome.equals("duplicate")) {
				logger.warn("DigitalStables refused reading " + ack.optString("serialnumber") + "/" + ack.opt("secondsTime") + ": " + outcome);
			}
		} catch (Exception e) {
			logger.warn("DigitalStables: bad ack: " + e.getMessage());
		}
	}

	// The file the factory writes at Send To DS: devicesheart.login, annabelle.serialnumber, devicesheart.password.
	// Sets login and annabelleSerialNumber, returns the password.
	private char[] readSettings() throws IOException {
		if (settingsFile.isEmpty()) throw new IOException("no DigitalStables Settings File in the Denome");
		long modified = new File(settingsFile).lastModified();
		Properties properties = new Properties();
		try (InputStream in = new FileInputStream(settingsFile)) {
			properties.load(in);
		}
		String fileLogin = properties.getProperty("devicesheart.login", "").trim();
		String serialNumber = properties.getProperty("annabelle.serialnumber", "").trim().toLowerCase();
		String password = properties.getProperty("devicesheart.password", "").trim();
		if (fileLogin.isEmpty()) throw new IOException("no devicesheart.login in " + settingsFile);
		if (serialNumber.isEmpty()) throw new IOException("no annabelle.serialnumber in " + settingsFile);
		if (password.isEmpty()) throw new IOException("no devicesheart.password in " + settingsFile);
		login = fileLogin;
		annabelleSerialNumber = serialNumber;
		settingsFileModified = modified;
		return password.toCharArray();
	}

	private void pruneNowAndThen() {
		long now = System.currentTimeMillis();
		if (now - lastPrune < PRUNE_EVERY_MS) return;
		lastPrune = now;
		try {
			int deleted = DevicesOutbox.deleteOldAcked();
			if (deleted > 0) logger.info("DigitalStables: deleted " + deleted + " acked outbox rows older than " + DevicesOutbox.KEEP_ACKED_DAYS + " days");
		} catch (Exception e) {
			logger.warn("DigitalStables: could not prune the outbox: " + e.getMessage());
		}
	}

	private void disconnectQuietly() {
		if (client == null) return;
		try {
			if (client.isConnected()) client.disconnectForcibly(1000, 1000);
		} catch (MqttException e) {
			// going away anyway
		}
		try {
			client.close();
		} catch (MqttException e) {
			// going away anyway
		}
		client = null;
	}

	// The Hypothalamus closes the writer after every command; the MQTT connection must survive that.
	@Override
	public void close() {
	}

	@Override
	public void flush() {
	}
}
