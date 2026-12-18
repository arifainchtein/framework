package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import java.io.BufferedWriter;
import java.io.Writer;

import org.apache.log4j.Logger;

/**
 * Receives the commands the pulse sends (GetSensorData, life cycle events) and hands them to ChinampaReader, which
 * makes the answer. Nothing goes to the board from here: ChinampaMicroController reads it when the answer is asked.
 */
public class ChinampaWriter extends BufferedWriter {

	private final Logger logger = Logger.getLogger(getClass());
	private final ChinampaReader reader;

	public ChinampaWriter(Writer out, ChinampaReader r) {
		super(out);
		reader = r;
	}

	@Override
	public void write(String command, int off, int len) {
		reader.setCurrentCommand(command);
		if (!"GetSensorData".equals(command)) logger.debug("Chinampa: " + command);
	}

	@Override
	public void write(String command) {
		write(command, 0, command == null ? 0 : command.length());
	}

	@Override
	public void flush() {
	}

	@Override
	public void close() {
	}
}
