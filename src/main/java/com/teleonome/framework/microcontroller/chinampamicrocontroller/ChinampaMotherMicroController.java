package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.TimeZone;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.denome.DenomeUtils;
import com.teleonome.framework.denome.Identity;
import com.teleonome.framework.exception.MicrocontrollerCommunicationException;
import com.teleonome.framework.hypothalamus.Hypothalamus;
import com.teleonome.framework.microcontroller.SimpleMicroController;
import com.teleonome.framework.utils.Utils;

// com.teleonome.framework.microcontroller.chinampamicrocontroller.ChinampaMotherMicroController
/**
 * Chinampa's mother (2027-01-02, added to the Denome by ChinampaMother.sperm): a Wally with an OLED, five LEDs and a slide switch on the
 * Pi's USB, running ChinampaMother.ino. It hears the Chinampa device (the greenhouse controller) over LoRa.
 *
 * Each pulse: the board gets the time, the water readings with their colours (from Purpose:Sensor Data:Water Quality,
 * so this microcontroller must come after the Chinampa MicroController in the Processing Queue), and the Pi's address;
 * it answers with the last reading it heard. That becomes the pulse's line (ChinampaMotherAnswer has the positions) and,
 * when it is a new one, the telepathon of the Chinampa device.
 *
 * It extends SimpleMicroController for the 6-digit codes: they are checked on the Pi with the customer's secret
 * (SecretKey), so they work without the board. Without the board the pulse goes on too: the colours go grey.
 *
 * The board's slide switch can ask for a reboot of the Pi (two flicks, as RaEsp32). With "Has UserCommands" true in this
 * microcontroller's dene, MappedBusThread asks for it in every pass of the async cycle; it gets $Reboot, answers Rebooting
 * and reboots, as for any mother's button. No answer from the board is an Ok here, so it never waits longer than the timeout.
 *
 * Config parameters (Microcontroller Config Parameter denes, deneword name = dene name), all optional:
 *   Mother Serial Port       auto (default: the USB port with a CP210x, the Wally's chip) or a device, /dev/ttyUSB0
 *   Mother Serial Data Rate  115200
 */
public class ChinampaMotherMicroController extends SimpleMicroController {

	private static final long ANSWER_TIMEOUT_MILLIS = 3000;
	private static final String REBOOT_ANSWER = "Ok-UserCommand#Reboot";
	/** In the order of the board's Water command, and their colours are "<name> Status" */
	private static final String[] WATER_READINGS = { "pH", "Water Temperature", "Dissolved Oxygen", "DO Saturation" };

	private final Logger logger = Logger.getLogger(getClass());
	private String serialPortSetting = ChinampaMotherLink.PORT_AUTO;
	private int dataRate = 115200;
	private ChinampaMotherLink link;
	private ChinampaTelepathonIntake telepathonIntake;
	private ChinampaLoraDeserializer deserializer;
	private String lastReadingKey = "";
	private boolean lastReachable = true;  // to log only the changes
	// What the On Start Actions sent ($IPForLCD, $SSIDLCD): sent again each pulse, the board may have restarted
	private String ipAddressCommand = "";
	private String ssidCommand = "";

	public ChinampaMotherMicroController(Hypothalamus h, DenomeManager d, String n) {
		super(h, d, n);
	}

	@Override
	public void init(JSONArray configParams) throws MicrocontrollerCommunicationException {
		for (int i = 0; configParams != null && i < configParams.length(); i++) {
			try {
				JSONObject configDene = configParams.getJSONObject(i);
				String name = configDene.getString("Name");
				Object value = DenomeUtils.getDeneWordAttributeByDeneWordNameFromDene(configDene, name, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
				if (value == null) continue;
				if (name.equals("Mother Serial Port")) serialPortSetting = value.toString().trim();
				else if (name.equals("Mother Serial Data Rate")) dataRate = Integer.parseInt(value.toString().trim());
			} catch (JSONException | NumberFormatException e) {
				logger.warn(Utils.getStringException(e));
			}
		}
		link = new ChinampaMotherLink(serialPortSetting, dataRate, ANSWER_TIMEOUT_MILLIS);
		telepathonIntake = new ChinampaTelepathonIntake(aDenomeManager, hypothalamus, logger);
		deserializer = new ChinampaLoraDeserializer(aDenomeManager.getMnemosyneManager());
		try {
			logger.info("Chinampa mother: " + link.exchange("GetFirmware", "Ok-GetFirmware"));
		} catch (IOException e) {
			// not fatal: every pulse tries again (opening the port may also have restarted the board)
			logger.warn("Chinampa mother not answering yet: " + e.getMessage());
		}
	}

	/** The answer to what the pulse or the command bus wrote. Never null and never an exception: both would cost a pulse. */
	String answer(String command) {
		if (command.equals("GetSensorData")) return buildSensorLine();
		if (command.startsWith("IPAddr#")) ipAddressCommand = command;
		else if (command.startsWith("SSID#")) ssidCommand = command;
		try {
			return link.exchange(command.replace('\n', ' ').replace('\r', ' '), "Ok-");
		} catch (IOException e) {
			logger.debug("Chinampa mother: " + e.getMessage());
			return "Ok-NoBoard";
		}
	}

	private String buildSensorLine() {
		ChinampaMotherAnswer answer = null;
		String problem = "";
		try {
			// if the first one gets no answer the others are not tried, so a missing board costs one timeout
			long now = System.currentTimeMillis();
			link.exchange("Clock#" + (now + TimeZone.getDefault().getOffset(now)) / 1000, "Ok-");
			link.exchange(waterCommand(), "Ok-");
			if (!ipAddressCommand.isEmpty()) link.exchange(ipAddressCommand, "Ok-");
			if (!ssidCommand.isEmpty()) link.exchange(ssidCommand, "Ok-");
			String line = link.exchange("GetSensorData", ChinampaMotherAnswer.PREFIX);
			answer = ChinampaMotherAnswer.parse(line);
			if (answer == null) problem = "an answer I cannot read: " + line;
		} catch (IOException e) {
			problem = e.getMessage();
		}
		boolean reachable = answer != null;
		if (reachable != lastReachable) {
			if (reachable) logger.info("Chinampa mother answering again");
			else logger.warn("Chinampa mother not answering: " + problem);
		}
		lastReachable = reachable;
		if (!reachable) return ChinampaMotherAnswer.notReachablePulseLine();
		takeReading(answer);
		return answer.toPulseLine();
	}

	/** A reading not seen before becomes the telepathon. The board gives the same one each pulse until it hears another. */
	private void takeReading(ChinampaMotherAnswer answer) {
		if (!answer.hasReading() || answer.getReadingKey().equals(lastReadingKey)) return;
		lastReadingKey = answer.getReadingKey();
		try {
			JSONObject telepathon = deserializer.deserialise(aDenomeManager.getDenomeName(), answer, System.currentTimeMillis() / 1000);
			if (telepathon != null) telepathonIntake.accept(telepathon, deserializer.getSourceoriginaltime(), answer.getReadingLine());
		} catch (Exception e) {
			logger.warn("Chinampa mother: could not take the reading: " + Utils.getStringException(e));
		}
	}

	private String waterCommand() {
		StringBuilder command = new StringBuilder("Water");
		for (String reading : WATER_READINGS) {
			command.append('#').append(waterWord(reading)).append('#').append(waterWord(reading + " Status"));
		}
		return command.toString();
	}

	private String waterWord(String name) {
		try {
			Object value = aDenomeManager.getDeneWordAttributeByIdentity(new Identity(aDenomeManager.getDenomeName(),
					TeleonomeConstants.NUCLEI_PURPOSE, "Sensor Data", "Water Quality", name), TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
			return value == null ? "" : value.toString().replace('#', ' ').trim();
		} catch (Exception e) {
			logger.debug("Chinampa mother: no " + name + " in Water Quality: " + e.getMessage());
			return "";
		}
	}

	@Override
	public void reconnect() throws IOException {
		if (link != null) link.close();  // opened again at the next command
	}

	//
	// The writer keeps the command, the reader makes the answer when it is read (some callers never flush). Each writer
	// has its own command, shared with the reader asked for after it, so the pulse and the command bus do not mix.
	//
	private StringBuffer currentCommand = new StringBuffer();

	@Override
	public synchronized BufferedWriter getWriter() throws IOException {
		final StringBuffer command = new StringBuffer();
		currentCommand = command;
		return new BufferedWriter(new StringWriter()) {
			@Override
			public void write(String text, int off, int len) {
				command.setLength(0);
				command.append(text, off, off + len);
			}

			@Override
			public void write(String text) {
				write(text, 0, text.length());
			}

			@Override
			public void flush() {
				// MappedBusThread reads no answer to this one, it reboots at once: so it goes to the board now
				if (command.toString().equals(TeleonomeConstants.COMMAND_REBOOTING)) {
					logger.warn("Chinampa mother: reboot confirmed on the slide switch");
					answer(TeleonomeConstants.COMMAND_REBOOTING);
					command.setLength(0);
				}
			}

			@Override
			public void close() {
			}
		};
	}

	@Override
	public synchronized BufferedReader getReader() throws IOException {
		final StringBuffer command = currentCommand;
		return new BufferedReader(new StringReader("")) {
			private boolean rebootSaid = false;

			@Override
			public String readLine() {
				if (rebootSaid) {  // MappedBusThread reads on after $Reboot, until an Ok
					rebootSaid = false;
					return "Ok-UserCommand";
				}
				String answer = answer(command.toString().trim());
				rebootSaid = answer.equals(REBOOT_ANSWER);
				return rebootSaid ? TeleonomeConstants.COMMAND_REBOOT : answer;
			}

			@Override
			public boolean ready() {
				return true;
			}

			@Override
			public void close() {
			}
		};
	}
}
