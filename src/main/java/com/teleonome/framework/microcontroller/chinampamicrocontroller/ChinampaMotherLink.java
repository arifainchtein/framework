package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import com.teleonome.framework.microcontroller.TtySerialPort;

/**
 * 2027-01-02: the USB cable to Chinampa's mother board (ChinampaMother.ino, a Wally). One command, one line back.
 * Every wait has a limit, and after a failure the port is closed and opened again at the next command, so a board that
 * is unplugged, or plugged in again, costs the pulse a few seconds at most and comes back by itself.
 */
public class ChinampaMotherLink {

	public static final String PORT_AUTO = "auto";
	private static final File BY_ID = new File("/dev/serial/by-id");
	private static final long READ_TIMEOUT_MILLIS = 200;
	private static final int MAX_LINE_LENGTH = 4000;

	private final String portSetting;
	private final int dataRate;
	private final long answerTimeoutMillis;
	private TtySerialPort port;

	/** portSetting: a device (/dev/ttyUSB0), or auto = the USB port with the Wally's CP210x chip. */
	public ChinampaMotherLink(String portSetting, int dataRate, long answerTimeoutMillis) {
		this.portSetting = portSetting == null || portSetting.trim().isEmpty() ? PORT_AUTO : portSetting.trim();
		this.dataRate = dataRate;
		this.answerTimeoutMillis = answerTimeoutMillis;
	}

	/**
	 * Sends a command and returns the first line that starts with answerPrefix; anything else the board says (its boot
	 * messages) is skipped. IOException when there is no board or no answer in time.
	 */
	public synchronized String exchange(String command, String answerPrefix) throws IOException {
		try {
			open();
			InputStream in = port.getInputStream();
			while (in.available() > 0) in.read();  // what is waiting is an old answer
			OutputStream out = port.getOutputStream();
			out.write((command + "\n").getBytes(StandardCharsets.UTF_8));
			out.flush();
			return readAnswer(in, answerPrefix, command);
		} catch (IOException e) {
			close();
			throw e;
		}
	}

	private String readAnswer(InputStream in, String answerPrefix, String command) throws IOException {
		long deadline = System.currentTimeMillis() + answerTimeoutMillis;
		java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
		byte[] buffer = new byte[256];
		while (System.currentTimeMillis() < deadline) {
			int n;
			try {
				n = in.read(buffer, 0, buffer.length);
			} catch (TtySerialPort.SerialTimeoutException e) {
				continue;
			}
			if (n < 0) throw new IOException(port.getDevice() + " closed");
			for (int i = 0; i < n; i++) {
				if (buffer[i] != '\n') {
					if (line.size() < MAX_LINE_LENGTH) line.write(buffer[i]);
					continue;
				}
				String text = new String(line.toByteArray(), StandardCharsets.UTF_8).trim();
				line.reset();
				if (text.startsWith(answerPrefix)) return text;
			}
		}
		throw new IOException("no answer to " + command.split("#")[0] + " from " + port.getDevice() + " in " + answerTimeoutMillis + " ms");
	}

	private void open() throws IOException {
		if (port != null && port.isOpen()) return;
		String device = device();
		port = new TtySerialPort(device, dataRate, READ_TIMEOUT_MILLIS);
		if (!port.openPort()) throw new IOException("cannot open " + device);
	}

	public synchronized void close() {
		if (port != null) port.closePort();
		port = null;
	}

	/** The device to open. With auto: the by-id name, which stays the same whatever ttyUSB number the board gets. */
	private String device() throws IOException {
		if (!PORT_AUTO.equalsIgnoreCase(portSetting)) return portSetting;
		String[] names = BY_ID.list((dir, name) -> name.contains("CP210"));
		if (names == null || names.length == 0) throw new IOException("no Wally on USB (nothing with CP210 in " + BY_ID + ")");
		Arrays.sort(names);
		return new File(BY_ID, names[0]).getPath();
	}
}
