package com.teleonome.framework.microcontroller.chinampamicrocontroller;

import java.io.BufferedReader;
import java.io.Reader;

/**
 * Answers the command ChinampaWriter last received: GetSensorData returns the sensor line (ChinampaMicroController
 * reads the board), anything else "Ok" - this microcontroller has no actions yet.
 */
public class ChinampaReader extends BufferedReader {

	private final ChinampaMicroController controller;
	private String currentCommand = "";

	public ChinampaReader(Reader in, ChinampaMicroController c) {
		super(in);
		controller = c;
	}

	public void setCurrentCommand(String command) {
		currentCommand = command == null ? "" : command;
	}

	@Override
	public String readLine() {
		if (currentCommand.equals("GetSensorData")) return controller.buildSensorLine();
		return "Ok";
	}

	// the answer is made when it is read, so there is always one ready (MappedBusThread waits for ready())
	@Override
	public boolean ready() {
		return true;
	}

	@Override
	public void close() {
	}
}
