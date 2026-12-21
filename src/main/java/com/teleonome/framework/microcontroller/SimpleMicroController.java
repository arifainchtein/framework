package com.teleonome.framework.microcontroller;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.log4j.Logger;
import org.json.JSONArray;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.exception.MicrocontrollerCommunicationException;
import com.teleonome.framework.hypothalamus.Hypothalamus;
import com.teleonome.framework.security.totp.TOTP;
import com.teleonome.framework.utils.Utils;


public class SimpleMicroController extends MotherMicroController {
	StringWriter sw = new StringWriter();
	String  dataString="dataString";
	PlainReader plainReader;
	PlainWriter plainWriter;
	Logger logger = Logger.getLogger(getClass());
	String[] previousCodes= new String[3];
	int currentCommandCodeHistoryPos;
	int numberOfCommandCodesInHistory=5;
	String[] commandCodeHistory = new String[5];
	
	public SimpleMicroController(Hypothalamus h,DenomeManager d, String n) {
		super(h,d, n);
		// TODO Auto-generated constructor stub
	}

	
	@Override
	public void init(JSONArray params) throws MicrocontrollerCommunicationException {
		// TODO Auto-generated method stub
		 
	}


	@Override
	public BufferedReader getReader() throws IOException {
		return  plainReader;
	}

	@Override
	public BufferedWriter getWriter() throws IOException {
		// TODO Auto-generated method stub
		//
		// force a generation of the code so that the codehistory is always
		// populated with valid codes.
		//String code = getCommandCode();
		//logger.debug("generated code " + code);
		
		plainReader = new PlainReader(new StringReader(dataString), sw);
		 plainWriter = new PlainWriter(sw, plainReader);
		return plainWriter;
	}
 
	/** 2026-12-21: how old a code may be (15 minutes of 30 s steps), and how far ahead of this Pi's clock. */
	static final int CODE_STEPS_BACK = 15 * 60 / TOTP.TIME_STEP_SECONDS;
	static final int CODE_STEPS_AHEAD = 1;
	/** The older steps whose code was already accepted (each only once), oldest first. */
	private final java.util.ArrayDeque<Long> usedCodeSteps = new java.util.ArrayDeque<Long>();

	/**
	 * 2026-12-21: the same window as Cleotilde's board. A command is checked in the Hypothalamus's next async cycle,
	 * often more than 30 s after the code was typed, so only the current step made good codes fail ("Invalid Code"
	 * at Stop Hypothalamus on chinampa-teleonome). Accepted: the code of the current 30 s step or the next one (a
	 * phone slightly ahead), any number of times, or of one of the last 15 minutes, each once (so an old code seen
	 * once cannot be used again). The secret is read from SecretKey each time, so Allocate Teleonome needs no restart.
	 */
	public synchronized boolean verifyUserCommandCode(String userCode) throws IOException{
		if(userCode==null) return false;
		userCode = userCode.trim();
		if(!userCode.matches("\\d{6}")) return false;
		String base32String = FileUtils.readFileToString(new File("SecretKey"), "UTF-8").trim();
		long nowStep = System.currentTimeMillis() / 1000 / TOTP.TIME_STEP_SECONDS;
		int found = codeStepOffset(base32String, userCode, nowStep);
		if(found == Integer.MIN_VALUE) {
			logger.info("the code is not one of the last 15 minutes (is this Pi's clock right?)");
			return false;
		}
		if(found >= 0) return true;
		long step = nowStep + found;
		while(!usedCodeSteps.isEmpty() && usedCodeSteps.peekFirst() < nowStep - CODE_STEPS_BACK) usedCodeSteps.removeFirst();
		if(usedCodeSteps.contains(step)) {
			logger.info("the code from " + (-found * TOTP.TIME_STEP_SECONDS) + " s ago was already used");
			return false;
		}
		usedCodeSteps.addLast(step);
		logger.info("accepted a code from " + (-found * TOTP.TIME_STEP_SECONDS) + " s ago");
		return true;
	}

	/**
	 * Which step, relative to nowStep, the code belongs to: CODE_STEPS_AHEAD down to -CODE_STEPS_BACK, newest first
	 * (a code that happens to repeat counts as the newest), or Integer.MIN_VALUE when none.
	 */
	static int codeStepOffset(String base32Secret, String userCode, long nowStep) {
		TOTP totp = new TOTP();
		try {
			for(int offset = CODE_STEPS_AHEAD; offset >= -CODE_STEPS_BACK; offset--) {
				long millis = (nowStep + offset) * TOTP.TIME_STEP_SECONDS * 1000L;
				if(userCode.equals(totp.generateCurrentNumber(base32Secret, millis))) return offset;
			}
		} catch (GeneralSecurityException e) {
			Logger.getLogger(SimpleMicroController.class).warn(Utils.getStringException(e));
		}
		return Integer.MIN_VALUE;
	}
	
	@Override
	public  boolean rebootingHypothalamus() throws IOException{
		boolean toReturn=true;
		return toReturn;
	}
	
	@Override
	public  boolean shuttingDownHypothalamus() throws IOException{
		boolean toReturn=true;
		return toReturn;
	}
	
	
	@Override
	public String getCommandCode()  throws IOException {
		String code="";
		String base32String = FileUtils.readFileToString(new File("SecretKey"), "UTF-8").trim();
//		String chomped=StringUtils.chomp(unEncodedKey);
//		logger.debug("unEncodedKey = " + unEncodedKey + " chomped" + chomped);
		TOTP totp = new TOTP();
		try {
			
			code = totp.generateCurrentNumberFromBase32(base32String);
			logger.debug("chomped code = " + code );
			
		} catch (GeneralSecurityException e) {
			// TODO Auto-generated catch block
			e.printStackTrace();
		}
		logger.debug("returning code = " + code);
		boolean inHistory=false;
		
		for(int i=0;i<numberOfCommandCodesInHistory;i++){
	        if( commandCodeHistory[i]!=null && !commandCodeHistory[i].equals("") && code.equals( commandCodeHistory[i])) {
	        	inHistory=true;
	        	logger.debug("found in Code History=" + commandCodeHistory[i]);
	        }
	      }
		
		if(!inHistory) {
			if(currentCommandCodeHistoryPos<numberOfCommandCodesInHistory){
			      commandCodeHistory[currentCommandCodeHistoryPos]=code;
			      currentCommandCodeHistoryPos++;
		    }else{
		      for(int i=0;i<numberOfCommandCodesInHistory-1;i++){
		        commandCodeHistory[i]=commandCodeHistory[i+1];
		      }
		      commandCodeHistory[numberOfCommandCodesInHistory-1]=code;
		    }
			
		}
		
		
		for(int i=0;i<numberOfCommandCodesInHistory-1;i++){
			logger.debug("Code History=" + commandCodeHistory[i]);
		}
		
		return code;
	}


	@Override
	public String getDigitalGeppettoCommandCode() throws IOException {
		// TODO Auto-generated method stub
		String code="";
		String unEncodedKey = FileUtils.readFileToString(new File("DigitalGeppettoSecretKey"), "UTF-8").trim();
		TOTP totp = new TOTP();
		try {
			code = totp.generateCurrentNumberFromUnencodedString(StringUtils.chomp(unEncodedKey));
		} catch (GeneralSecurityException e) {
			// TODO Auto-generated catch block
			e.printStackTrace();
		}
		logger.debug("returning code = " + code);
		return code;
	}

}
