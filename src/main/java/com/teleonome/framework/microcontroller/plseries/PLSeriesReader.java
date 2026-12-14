package com.teleonome.framework.microcontroller.plseries;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.Reader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.DecimalFormat;
import java.util.Enumeration;

import javax.xml.bind.DatatypeConverter;

import org.apache.log4j.Logger;
import org.json.JSONArray;

import com.teleonome.framework.exception.SerialPortCommunicationException;
import com.teleonome.framework.utils.Utils;
import com.fazecast.jSerialComm.SerialPort;




public class PLSeriesReader extends BufferedReader {

	
	public final static String BOOST = "Boost";
	public final static String ABSORTION = "Absortion";
	public final static String EQUALIZE= "Equalize";
	public final static String FLOAT = "Float";
	int SERIAL_PORT_READ_TIMEOUT=3000;
	int NUMBER_OF_RETRIES=3;
	
	DecimalFormat decimalFormat = new DecimalFormat("###.##");
	
	Logger logger;
	InputStream serialPortInputStream = null;
	OutputStream serialPortOutputStream = null;
	private double voltageSystemCorrectorFactor=1;
	//
	// pl20 is 0.1
	//pl40 0.2
	// pl60=0.4
	private double chargeCurrentFactor=1;
	private String dataLine="";
	private int PAUSE_BETWEEN_DATA=500;
	private String currentCommand="";
	private boolean asyncMode=false;
	private boolean readerReady=true;
	// set by PLSeriesMicroController so a bad reply can discard stale bytes on the port
	private SerialPort serialPort=null;
	
	public PLSeriesReader(Reader in,InputStream io,OutputStream oo, int sv) {
		super(in);
		logger = Logger.getLogger(getClass());
		voltageSystemCorrectorFactor=sv/12;
		serialPortInputStream = io;
		 serialPortOutputStream = oo;
	}
	  
	public void setCurrentCommand(String s) {
		logger.debug("set current command=" +s);
			currentCommand=s;
		
	}
	
	public void setSerialPort(SerialPort p) {
		serialPort=p;
	}

	/**
	 * Every PL command is answered with exactly 2 bytes and every read takes exactly 2,
	 * so one stray byte (a late reply, line noise, a reply after a timed-out read) shifts
	 * every later read by one byte: the C8 lands in the second position, every value
	 * fails the C8 check, all retries fail too and the value goes out as -1, pulse after
	 * pulse, until Hypothalamus restarts. Discarding whatever is waiting on the port puts
	 * the next command back in step. Only called once per data read and after a bad
	 * reply, so the healthy path adds one native call per pulse.
	 */
	private void discardStaleInput(String reason) {
		if(serialPort==null)return;
		try {
			// give a late reply time to arrive so it is discarded too
			Thread.sleep(150);
		} catch (InterruptedException e) {
			logger.info(Utils.getStringException(e));
		}
		boolean ok = serialPort.flushIOBuffers();
		logger.info("PLA-discarding stale serial input, reason=" + reason + " ok=" + ok);
	}

	public void setAsyncMode(boolean b) {
		asyncMode=b;
	}
	@Override
	public String readLine(){
		logger.info("readLine, current Command=" +currentCommand + " asyncMode=" +asyncMode);
		
		if(currentCommand.startsWith("PulseStart")) {
			asyncMode=false;
			return "Ok-PulseStart";
		}else if(currentCommand.startsWith("PulseFinished")) {
			currentCommand="";
			return "Ok-PulseFinished";
		}else if(currentCommand.startsWith("GetSensorData") || currentCommand.startsWith("AsyncData")) {
			discardStaleInput("start of data read");
			int currentRetries=0;
			double currentLoad=0;
			boolean keepGoing=true;
			while(keepGoing) {
				logger.debug("Ra- about to read currentLoad, currentRetries=" + currentRetries );
				 currentLoad = getNewCurrentLoad();
				logger.debug("Ra- currentLoad" + currentLoad);
				if(currentLoad!=-99) {
					keepGoing=false;
				}else {
					//
					// bad data try again
					discardStaleInput("bad currentLoad reply");
					currentRetries++;
					if(currentRetries<NUMBER_OF_RETRIES) {
						keepGoing=true;
					}else {
						keepGoing=false;
						currentLoad=-1;
					}
				}
				try {
					Thread.sleep(PAUSE_BETWEEN_DATA);
				} catch (InterruptedException e3) {
					// TODO Auto-generated catch block
					logger.info(Utils.getStringException(e3));
				}
				
			}
				
			
			 currentRetries=0;
			 keepGoing=true;
			double batteryVoltage=0;
			while(keepGoing) {
				logger.debug("Ra-" + "about to read voltage, currentRetries=" + currentRetries);
				batteryVoltage  = getNewCurrentVoltage();
				logger.debug("Ra- batteryVoltage" + batteryVoltage);
				
				if(batteryVoltage!=-99) {
					keepGoing=false;
				}else {
					//
					// bad data try again
					discardStaleInput("bad batteryVoltage reply");
					currentRetries++;
					if(currentRetries<NUMBER_OF_RETRIES) {
						keepGoing=true;
					}else {
						keepGoing=false;
						batteryVoltage=-1;
					}
				}
				try {
					Thread.sleep(PAUSE_BETWEEN_DATA);
				} catch (InterruptedException e3) {
					// TODO Auto-generated catch block
					logger.info(Utils.getStringException(e3));
				}
			}
			
				
			
			 currentRetries=0;
			 keepGoing=true;
			 String batteryState = "NA";
			while(keepGoing) {
				 batteryState = getNewBatteryState();
				logger.debug("Ra-" + "battery state=" +  batteryState);
				
				if(!batteryState.equals("NA")) {
					keepGoing=false;
				}else {
					//
					// bad data try again
					discardStaleInput("bad batteryState reply");
					currentRetries++;
					if(currentRetries<NUMBER_OF_RETRIES) {
						keepGoing=true;
					}else {
						keepGoing=false;
						batteryState="NA";
					}
				}
				try {
					Thread.sleep(PAUSE_BETWEEN_DATA);
				} catch (InterruptedException e3) {
					// TODO Auto-generated catch block
					logger.info(Utils.getStringException(e3));
				}
			}
			
			
		
			 currentRetries=0;
			 keepGoing=true;
			 double currentCharge=0;
			while(keepGoing) {
				logger.debug("Ra-" + "about to read newcurrentCharge, currentRetries=" + currentRetries);
				 currentCharge  = getNewCurrentCharge();
				logger.debug("Ra- currentCharge" + currentCharge);

				if(currentCharge!=-99) {
					keepGoing=false;
				}else {
					//
					// bad data try again
					discardStaleInput("bad currentCharge reply");
					currentRetries++;
					if(currentRetries<NUMBER_OF_RETRIES) {
						keepGoing=true;
					}else {
						keepGoing=false;
						currentCharge=-1;
					}
				}
				try {
					Thread.sleep(PAUSE_BETWEEN_DATA);
				} catch (InterruptedException e3) {
					// TODO Auto-generated catch block
					logger.info(Utils.getStringException(e3));
				}
			}
			double maxBatVoltageToday = 55;//getMaxBatVoltageToday();
			double minBatVoltageToday  = 46;//getMinBatVoltageToday();
			double totalChargeAmpHoursForToday = 10;//getTotalChargeAmpHoursForToday();
			double currentStateOfCharge = getNewCurrentStateOfCharge();
			if(currentStateOfCharge==-99)discardStaleInput("bad stateOfCharge reply");
			double totalLoadAmpHoursForToday = 100;//getTotalLoadAmpHoursForToday();
			String prefix="";
			logger.info("about to return ");
			if(currentCommand.equals("AsyncData"))prefix =  "AsyncCycleUpdate#";
			dataLine =prefix + batteryVoltage+ "#"+ currentCharge + "#"+ currentLoad+ "#" + currentStateOfCharge + "#"+ batteryState + "#"+ totalLoadAmpHoursForToday+ "#"+ totalChargeAmpHoursForToday + "#"+ minBatVoltageToday +"#" + maxBatVoltageToday;
			
			logger.info("plseries returning " + dataLine);
			currentCommand="";
			return dataLine;
		}else {
			currentCommand="";
			return "Ok";
		}
		
		
		
//		
//		double maxBatVoltageToday = getMaxBatVoltageToday();
//		logger.debug("Ra- maxBatVoltageToday" + maxBatVoltageToday);
//		try {
//			Thread.sleep(PAUSE_BETWEEN_DATA);
//		} catch (InterruptedException e3) {
//			// TODO Auto-generated catch block
//			logger.info(Utils.getStringException(e3));
//		}
//		logger.debug("Ra- about to get minBatVoltageToday" );
//		double minBatVoltageToday  = getMinBatVoltageToday();
//		logger.debug("Ra- minBatVoltageToday" + minBatVoltageToday);
//		try {
//			Thread.sleep(PAUSE_BETWEEN_DATA);
//		} catch (InterruptedException e3) {
//			// TODO Auto-generated catch block
//			logger.info(Utils.getStringException(e3));
//		}
//		
//		logger.debug("Ra- about totalChargeAmpHoursForToday" );
//		double totalChargeAmpHoursForToday = getTotalChargeAmpHoursForToday();
//		logger.debug("Ra- totalChargeAmpHoursForToday" + totalChargeAmpHoursForToday);
//		try {
//			Thread.sleep(PAUSE_BETWEEN_DATA);
//		} catch (InterruptedException e3) {
//			// TODO Auto-generated catch block
//			logger.info(Utils.getStringException(e3));
//		}
//		
//		
//		logger.debug("Ra- about to get currentStateOfCharge" );
//		double currentStateOfCharge = getCurrentStateOfCharge();
//		logger.debug("Ra- currentStateOfCharge" + currentStateOfCharge);
//		
//		try {
//			Thread.sleep(PAUSE_BETWEEN_DATA);
//		} catch (InterruptedException e3) {
//			// TODO Auto-generated catch block
//			logger.info(Utils.getStringException(e3));
//		}
//		
//		
//		
//		
//		logger.debug("Ra- about to get totalLoadAmpHoursForToday" );
//		double totalLoadAmpHoursForToday =  getTotalLoadAmpHoursForToday();
//		logger.debug("Ra- totalLoadAmpHoursForToday" + totalLoadAmpHoursForToday);
//		try {
//			Thread.sleep(PAUSE_BETWEEN_DATA);
//		} catch (InterruptedException e3) {
//			// TODO Auto-generated catch block
//			logger.info(Utils.getStringException(e3));
//		}
		
		
		
		
	}
	
	public double getCurrentCharge() {
		// TODO Auto-generated method stub
		
		try {
		//	//logger.debug("about to getCurrentCharge");
			
			//
			// for pla
			//
			
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 205 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 229 );
			serialPortOutputStream.write( 4);
			
			serialPortOutputStream.flush();
			try {
				Thread.sleep(170);
			} catch (InterruptedException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}
			
			byte[] buffer = new byte[2];
			logger.debug("point 3 normal read");
			//serialPortInputStream.read(buffer);
			//logger.debug("readCount simpe read=" + buffer.length);
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			//logger.debug("readCount=" + readCount);
			double chargeCurrent=0;
			if(readCount>0) {
				
				int high = buffer[1] >= 0 ? buffer[1] : 256 + buffer[1];
				int low = buffer[0] >= 0 ? buffer[0] : 256 + buffer[0];

				int res = low | (high << 8);
				
				logger.debug("getCurrentCharge res res res :" + res);
				
				
				String hex = DatatypeConverter.printHexBinary(buffer);
				logger.debug("hex=" + hex);
				
				
				int responseCode = convertByteToInt(buffer);
				logger.debug("getCurrentCharge responseCode one byte buffer:" + responseCode);
				
				if(responseCode==200){
					// serialPortInputStream.read(buffer);
					byte[] buf2 = new byte[2];
					 readCount = readInputStreamWithTimeout(serialPortInputStream, buf2, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
					//logger.debug("getCurrentCharge after 200 readCount=" + readCount);

					 String hex2 = DatatypeConverter.printHexBinary(buf2);
						logger.debug("he2x=" + hex2);
						
						
					 int high2 = buf2[1] >= 0 ? buf2[1] : 256 + buf2[1];
						int low2 = buffer[0] >= 0 ? buf2[0] : 256 + buf2[0];

						int res2= low2 | (high2 << 8);
						logger.debug("about to loop over");
						for (int i = 0; i < buf2.length; ++i)
					         logger.debug((char)buf2[i]);
						
						
						logger.debug("getCurrentCharge res res res22 :" + res2);
						
					double chargeCurrentUnprocessed = convertByteToDouble(buf2);
					chargeCurrent = round(chargeCurrentUnprocessed*chargeCurrentFactor,2);
					logger.debug("getCurrentCharge charge buffer+" + buffer + " chargeCurrentUnprocessed=" + chargeCurrentUnprocessed +" current= " + chargeCurrent);
				}else{
					logger.debug("PLA-"+"getCurrentCharge, returning 0 because response code was " + responseCode);
					logger.debug("getCurrentCharge, returning 0 because response code was " + responseCode);	
				}



			}
        	return chargeCurrent;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		
		return -1;
	}
	
	public String getNewBatteryState(){
		try {
			logger.debug("about to getBatteryState");
			
			//
			// for pla
			//
			
			long rssBeforeWrite = getProcessRssKb();
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 101 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 125 );
			serialPortOutputStream.write( 4);

			serialPortOutputStream.flush();
			long rssAfterWrite = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewBatteryState phase=write beforeKb=" + rssBeforeWrite + " afterKb=" + rssAfterWrite + " deltaKb=" + (rssAfterWrite - rssBeforeWrite));

			try {
				Thread.sleep(170);
			} catch (InterruptedException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}

			byte[] buffer = new byte[2];
			logger.debug("getNewBatteryState about to read");

			long rssBeforeRead = getProcessRssKb();
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			long rssAfterRead = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewBatteryState phase=read beforeKb=" + rssBeforeRead + " afterKb=" + rssAfterRead + " deltaKb=" + (rssAfterRead - rssBeforeRead));
			logger.debug("readCount=" + readCount);

			String hex = DatatypeConverter.printHexBinary(buffer);
			logger.debug("getNewBatteryState  2byte hex=" + hex);
			
		
        	

			String firstByte=hex.substring(0, 2);
			String secondByte=hex.substring(2, 4);
			String status="NA";
			double chargeCurrent=0;
			if(firstByte.equals("C8")) {
				byte returnData = buffer[1];
            	int result = buffer[0] & 3;
            	logger.debug("PLA-"+"getBatteryState= " +result);
            	
            	//logger.debug("buffer[0]=" + buffer[0]  + " getState " + result);
            	
            	switch(result){
            		case 0:
            			status=BOOST;
            			break;
            		case 1:
            			status=EQUALIZE;
            			break;
            		case 2:
            			status=ABSORTION;
            			break;
            		case 3:
            			status=FLOAT;
            			break;
            			
            	}
			}else {
				status="NA";
			}
        	
        	
        	logger.debug("PLA-"+"getBatteryState returning = " +status);
        	
        	return status;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		return "";
	}
	
	public double getNewCurrentLoad() {
		// TODO Auto-generated method stub
		try {
			////logger.debug("about to getCurrentLoad");
			
			//
			// for pla
			//
			
			
			long rssBeforeWrite = getProcessRssKb();
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 206 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 230 );
			serialPortOutputStream.write( 4);
			serialPortOutputStream.flush();
			long rssAfterWrite = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewCurrentLoad phase=write beforeKb=" + rssBeforeWrite + " afterKb=" + rssAfterWrite + " deltaKb=" + (rssAfterWrite - rssBeforeWrite));

			try {
				Thread.sleep(70);
			} catch (InterruptedException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}

			byte[] buffer = new byte[2];
			logger.debug("about to read new wy with byte[2]");
			//serialPortInputStream.read(buffer);


			long rssBeforeRead = getProcessRssKb();
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			long rssAfterRead = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewCurrentLoad phase=read beforeKb=" + rssBeforeRead + " afterKb=" + rssAfterRead + " deltaKb=" + (rssAfterRead - rssBeforeRead));
			logger.debug("readCount=" + readCount);


			String hex = DatatypeConverter.printHexBinary(buffer);
			logger.debug("load  2byte hex=" + hex);
			

			String firstByte=hex.substring(0, 2);
			String secondByte=hex.substring(2, 4);
			
			double loadCurrent=-99;
			if(firstByte.equals("C8")) {
				int loadCurrentUnprocessed = Integer.parseInt(secondByte.trim(), 16 );
				logger.debug(" loadCurrentUnprocessed=" + loadCurrentUnprocessed);
				loadCurrent = round(loadCurrentUnprocessed*chargeCurrentFactor,2);
			}
			
			
        	
        	return loadCurrent;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		
		return -1;	
		}
	
	
	
	
	public double getNewCurrentVoltage() {
		try {
			logger.debug("about to getNewCurrentVoltage data, serialPortInputStream=" + serialPortInputStream);
			
			//
			// for pla
			//
			long rssBeforeWrite = getProcessRssKb();
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 50 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 74 );
			serialPortOutputStream.write( 4 );


			serialPortOutputStream.flush();
			long rssAfterWrite = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewCurrentVoltage phase=write beforeKb=" + rssBeforeWrite + " afterKb=" + rssAfterWrite + " deltaKb=" + (rssAfterWrite - rssBeforeWrite));
			try {
				Thread.sleep(70);
			} catch (InterruptedException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}

		    logger.debug("about to read data after sending");

			byte[] buffer = new byte[2];
			logger.debug("point 3c");
		//	serialPortInputStream.read(buffer);
			long rssBeforeRead = getProcessRssKb();
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			long rssAfterRead = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewCurrentVoltage phase=read beforeKb=" + rssBeforeRead + " afterKb=" + rssAfterRead + " deltaKb=" + (rssAfterRead - rssBeforeRead));
			logger.debug("readCount=" + readCount);

			String hex = DatatypeConverter.printHexBinary(buffer);
			logger.debug("voltage  4byte hex=" + hex);
			String firstByte=hex.substring(0, 2);
			String secondByte=hex.substring(2, 4);

			double voltage=-99;
			if(firstByte.equals("C8")) {
				int voltageUnprocessed = Integer.parseInt(secondByte.trim(), 16 );
				logger.debug("volatge unprocessed, voltageUnprocessed=" + voltageUnprocessed);
	        	voltage = round(0.1*voltageUnprocessed*voltageSystemCorrectorFactor,2);
			}
			
			
			
        	 logger.debug("rutrn voltageg=" + voltage);
			return voltage;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		return -1;
	}
	
	public double getNewCurrentStateOfCharge(){
		try {
			////logger.debug("about to getCurrentLoad");
			
			//
			// for pla
			//
			
			long rssBeforeWrite = getProcessRssKb();
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 181 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 205 );
			serialPortOutputStream.write( 4);

			serialPortOutputStream.flush();
			long rssAfterWrite = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewCurrentStateOfCharge phase=write beforeKb=" + rssBeforeWrite + " afterKb=" + rssAfterWrite + " deltaKb=" + (rssAfterWrite - rssBeforeWrite));


			byte[] buffer = new byte[2];
			////logger.debug("point 3c");
			//serialPortInputStream.read(buffer);
			long rssBeforeRead = getProcessRssKb();
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			long rssAfterRead = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewCurrentStateOfCharge phase=read beforeKb=" + rssBeforeRead + " afterKb=" + rssAfterRead + " deltaKb=" + (rssAfterRead - rssBeforeRead));

			double newCurrentStateOfCharge=-99;
			String hex = DatatypeConverter.printHexBinary(buffer);
			logger.debug("currentStateOfCharge  2byte hex=" + hex);
			

			String firstByte=hex.substring(0, 2);
			String secondByte=hex.substring(2, 4);
			
			
			if(firstByte.equals("C8")) {
				 newCurrentStateOfCharge = Integer.parseInt(secondByte.trim(), 16 );
				logger.debug("getNewCurrentStateOfCharge unprocessed, newCurrentStateOfCharge=" + newCurrentStateOfCharge);
				newCurrentStateOfCharge = round(newCurrentStateOfCharge,2);
			}
			
			
			
			
        	////logger.debug("getCurrentCharge charge buffer+" + buffer + " chargeCurrentUnprocessed=" + loadCurrentUnprocessed +" current= " + loadCurrent);
			return newCurrentStateOfCharge;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		return -1;
	}
	
	public double getCurrentVoltage() {
		try {
			logger.debug("about to getCurrentVoltage data, serialPortInputStream=" + serialPortInputStream);
			
			//
			// for pla
			//
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 50 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 74 );
			serialPortOutputStream.write( 4 );
			
			serialPortOutputStream.flush();
			try {
				Thread.sleep(70);
			} catch (InterruptedException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}
			
		    logger.debug("about to read data after sending");
			
			byte[] buffer = new byte[2];
			logger.debug("point 3c");
		//	serialPortInputStream.read(buffer);
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			logger.debug("readCount=" + readCount);
			
			String hex = DatatypeConverter.printHexBinary(buffer);
			logger.debug("voltage  4byte hex=" + hex);
			
			
			
			
			int responseCode = convertByteToInt(buffer);
			logger.debug("getCurrentVoltage responseCode:" + responseCode);
        	double voltage=0;
        	if(responseCode==200){
	        	//serialPortInputStream.read(buffer);
        		byte[] buf2 = new byte[2];
	        	readCount = readInputStreamWithTimeout(serialPortInputStream, buf2, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
    			
	        	String hex2 = DatatypeConverter.printHexBinary(buf2);
				logger.debug("hex2=" + hex2);
				
        		logger.debug("getCurrentVoltage after 200 with buf2, readCount=" + readCount);
    		
        		
	        	int voltageUnprocessed = convertByteToInt(buf2);
	        	voltage = round(0.1*voltageUnprocessed*voltageSystemCorrectorFactor,2);
 			}else{
 				logger.debug("PLA-"+"getCurrentVoltage, returning 0 because response code was " + responseCode);
 				//logger.debug("getCurrentVoltage, returning 0 because response code was " + responseCode);
 				
 			}
        	 logger.debug("rutrn voltageg=" + voltage);
			return voltage;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		return -1;
	}
	
	public String getBatteryState(){
		try {
			logger.debug("about to getBatteryState");
			
			//
			// for pla
			//
			
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 101 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 125 );
			serialPortOutputStream.write( 4);
			
			serialPortOutputStream.flush();
			
			
			byte[] buffer = new byte[2];
			logger.debug("line 284");
		//	serialPortInputStream.read(buffer);
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			logger.debug("readCount=" + readCount);
		
			int responseCode = convertByteToInt(buffer);
        	logger.debug("getState responseCode:" + responseCode);
        	
        	
        	String status="";
        	if(responseCode==200){
        	//	serialPortInputStream.read(buffer);
        		
        		 readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
    			logger.debug("battery state, after 200 readCount=" + readCount);
    		
    			
            	byte returnData = buffer[1];
            	int result = buffer[0] & 3;
            	logger.debug("PLA-"+"getBatteryState= " +result);
            	
            	//logger.debug("buffer[0]=" + buffer[0]  + " getState " + result);
            	
            	switch(result){
            		case 0:
            			status=BOOST;
            			break;
            		case 1:
            			status=EQUALIZE;
            			break;
            		case 2:
            			status=ABSORTION;
            			break;
            		case 3:
            			status=FLOAT;
            			break;
            			
            	}
 			}else{
 				logger.debug("PLA-"+"getBatteryState, returning 0 because response code was " + responseCode);
 				//logger.debug("getBatteryState, returning NA because response code was " + responseCode);
 				status="NA";
 			}
 			////logger.debug("getCurrentCharge charge buffer+" + buffer + " chargeCurrentUnprocessed=" + loadCurrentUnprocessed +" current= " + loadCurrent);
        	logger.debug("PLA-"+"getBatteryState returning = " +status);
        	
        	return status;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		return "";
	}
	
	
	public double getCurrentStateOfCharge(){
		try {
			////logger.debug("about to getCurrentLoad");
			
			//
			// for pla
			//
			
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 181 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 205 );
			serialPortOutputStream.write( 4);
			
			serialPortOutputStream.flush();
			
			
			byte[] buffer = new byte[2];
			////logger.debug("point 3c");
			//serialPortInputStream.read(buffer);
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			
			int responseCode = convertByteToInt(buffer);
        	logger.debug("PLA-"+"getCurrentStateOfCharge responseCode:" + responseCode);
        	
			double loadCurrent=0;
        	if(responseCode==200){
        		//serialPortInputStream.read(buffer);
            	
        		readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
    			logger.debug("getCurrentStateOfCharge after 200 readCount=" + readCount);
    		
    			
        		double loadCurrentUnprocessed = convertByteToDouble(buffer);
            	logger.debug("PLA-"+"getCurrentStateOfCharge loadCurrentUnprocessed:" + loadCurrentUnprocessed);
            	loadCurrent = round(loadCurrentUnprocessed*chargeCurrentFactor,2);
 			}else{
 				logger.debug("PLA-"+"getCurrentStateOfCharge, returning 0 because response code was " + responseCode);
 				//logger.debug("getCurrentStateOfCharge, returning 0 because response code was " + responseCode);
 				
 			}
        	
        	////logger.debug("getCurrentCharge charge buffer+" + buffer + " chargeCurrentUnprocessed=" + loadCurrentUnprocessed +" current= " + loadCurrent);
			return loadCurrent;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		return -1;
	}
	
	public double getCurrentLoad() {
		// TODO Auto-generated method stub
		try {
			////logger.debug("about to getCurrentLoad");
			
			//
			// for pla
			//
			
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 206 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 230 );
			serialPortOutputStream.write( 4);
			
			serialPortOutputStream.flush();
			
			
			byte[] buffer = new byte[2];
			logger.debug("about to read new wy with byte[2]");
			//serialPortInputStream.read(buffer);
			
			
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			logger.debug("readCount=" + readCount);
		

			String hex = DatatypeConverter.printHexBinary(buffer);
			logger.debug("load  2byte hex=" + hex);
			
			
			
			int responseCode = convertByteToInt(buffer);
			logger.debug("getCurrentLoad responseCode:" + responseCode);
        	
			
			double loadCurrent=0;
			logger.debug("PLA-"+"getCurrentLoad responseCode=" + responseCode);
			
        	if(responseCode==200){
        		//serialPortInputStream.read(buffer);
        		byte[] buf2 = new byte[2];
        		readCount = readInputStreamWithTimeout(serialPortInputStream, buf2, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
    			logger.debug("getCurrentLOad after 200 readCount=" + readCount);
    		
    			
            	double loadCurrentUnprocessed = convertByteToDouble(buf2);
            	loadCurrent = round(loadCurrentUnprocessed*chargeCurrentFactor,2);
     			logger.debug("PLA-"+"getCurrentLoad charge buffer+" + buffer + " chargeCurrentUnprocessed=" + loadCurrentUnprocessed +" current= " + loadCurrent);
    			//logger.debug("getCurrentLoad charge buffer+" + buffer + " chargeCurrentUnprocessed=" + loadCurrentUnprocessed +" current= " + loadCurrent);
    	 	}else{
 				logger.debug("PLA-"+"getCurrentLoad, returning 0 because response code was " + responseCode);
 				//logger.debug("getCurrentLoad, returning 0 because response code was " + responseCode);	
 			}
        	return loadCurrent;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		
		return -1;	
		}
	
	
	
	public double getNewCurrentCharge() {
		// TODO Auto-generated method stub
		
		try {
		//	//logger.debug("about to getCurrentCharge");
			
			//
			// for pla
			//
			
			long rssBeforeWrite = getProcessRssKb();
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 205 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 229 );
			serialPortOutputStream.write( 4);

			serialPortOutputStream.flush();
			long rssAfterWrite = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewCurrentCharge phase=write beforeKb=" + rssBeforeWrite + " afterKb=" + rssAfterWrite + " deltaKb=" + (rssAfterWrite - rssBeforeWrite));
			try {
				Thread.sleep(70);
			} catch (InterruptedException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}

			byte[] buffer = new byte[2];
			logger.debug("getNewCurrentCharge about to read");

			long rssBeforeRead = getProcessRssKb();
			int readCount = readInputStreamWithTimeout(serialPortInputStream, buffer, SERIAL_PORT_READ_TIMEOUT);  // 6 second timeout
			long rssAfterRead = getProcessRssKb();
			logger.warn("RSS-INSTRUMENT method=getNewCurrentCharge phase=read beforeKb=" + rssBeforeRead + " afterKb=" + rssAfterRead + " deltaKb=" + (rssAfterRead - rssBeforeRead));
			logger.debug("readCount=" + readCount);

			String hex = DatatypeConverter.printHexBinary(buffer);
			logger.debug("getNewCurrentCharge  2byte hex=" + hex);
			

			String firstByte=hex.substring(0, 2);
			String secondByte=hex.substring(2, 4);
			
			double chargeCurrent=-99;
			if(firstByte.equals("C8")) {
				int chargeCurrentUnprocessed = Integer.parseInt(secondByte.trim(), 16 );
				logger.debug("getNewCurrentCharge chargeCurrentUnprocessed=" + chargeCurrentUnprocessed);
				chargeCurrent = round(chargeCurrentUnprocessed*chargeCurrentFactor,2);
			}
			
        	return chargeCurrent;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		
		return -1;
	}

	public double getTotalLoadAmpHoursForToday() {
		// TODO Auto-generated method stub
		try {
			////logger.debug("about to getTotalChargeAmpHoursForToday");
			
			//
			// for pla
			//
			/*
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 198 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 222 );
			serialPortOutputStream.write( 4);
			*/
			serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 203 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 227 );
			serialPortOutputStream.write( 4);
			
			serialPortOutputStream.flush();
			
			
			byte[] buffer = new byte[2];
			////logger.debug("point 3c");
			serialPortInputStream.read(buffer);
			int responseCode = convertByteToInt(buffer);
        //	//logger.debug("getTotalChargeAmpHoursForToday responseCode:" + responseCode);
        	
        	serialPortInputStream.read(buffer);
        	double chargeLoadUnprocessed = convertByteToDouble(buffer);
        	//
        	// do the high byte
        	//
        	serialPortOutputStream.write( 20 );
			serialPortOutputStream.write( 204 );
			serialPortOutputStream.write( 0 );
			serialPortOutputStream.write( 228 );
			serialPortOutputStream.write( 4);
			
			serialPortOutputStream.flush();
			
			
			buffer = new byte[2];
			////logger.debug("point 3c");
			serialPortInputStream.read(buffer);
			responseCode = convertByteToInt(buffer);
        //	//logger.debug("getTotalChargeAmpHoursForToday responseCode:" + responseCode);
        	
			double chargeLoadAmperHours=0;
        	if(responseCode==200){
        		//serialPortInputStream.read(buffer);
            	
        		double chargeLoadUnprocessedHighByte = convertByteToDouble(buffer);
            	
            	//logger.debug("load low byte:" + chargeLoadUnprocessed + " load high byte:" +  chargeLoadUnprocessedHighByte);
            	double totalEnergy = chargeLoadUnprocessed + chargeLoadUnprocessedHighByte*256;
     			chargeLoadAmperHours = round(totalEnergy*chargeCurrentFactor,2);
     		//	//logger.debug("getTotalChargeAmpHoursForToday charge buffer+" + buffer + " chargeCurrentUnprocessed=" + chargeCurrentUnprocessed +" chargeCurrentAmperHours= " + chargeCurrentAmperHours);
        	}else{
 				logger.debug("PLA-"+"getTotalLoadAmpHoursForToday, returning 0 because response code was " + responseCode);
 				//logger.debug("getTotalLoadAmpHoursForToday, returning 0 because response code was " + responseCode);	
 			}
        	return chargeLoadAmperHours;
		} catch( IOException e ) {
			e.printStackTrace();
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			e.printStackTrace(pw);
			logger.debug("PLA-"+sw.toString());
			//logger.debug(sw.toString());
		}
		
		return -1;
	}

	
	public double getTotalChargeAmpHoursForToday() {
		// TODO Auto-generated method stub
		
				try {
					////logger.debug("about to getTotalChargeAmpHoursForToday");
					
					//
					// for pla
					// anything below 256 amp will be handled by the low byte
					// which has address of 188
					// anything above that will be handled by high byte 
					// which has address of 189
					//
					
					serialPortOutputStream.write( 20 );
					serialPortOutputStream.write( 188 );
					serialPortOutputStream.write( 0 );
					serialPortOutputStream.write( 212 );
					serialPortOutputStream.write( 4);
					
					serialPortOutputStream.flush();
					
					
					byte[] buffer = new byte[2];
					////logger.debug("point 3c");
					serialPortInputStream.read(buffer);
					int responseCode = convertByteToInt(buffer);
		        //	//logger.debug("getTotalChargeAmpHoursForToday responseCode:" + responseCode);
		        	
		        	serialPortInputStream.read(buffer);
		        	double chargeCurrentUnprocessedLowByte = convertByteToDouble(buffer);
		        	//
		        	// do the high byte value
		        	//
		        	serialPortOutputStream.write( 20 );
					serialPortOutputStream.write( 189 );
					serialPortOutputStream.write( 0 );
					serialPortOutputStream.write( 213 );
					serialPortOutputStream.write( 4);
					
					serialPortOutputStream.flush();
					
					
					buffer = new byte[2];
					////logger.debug("point 3c");
					serialPortInputStream.read(buffer);
					responseCode = convertByteToInt(buffer);
		        //	//logger.debug("getTotalChargeAmpHoursForToday responseCode:" + responseCode);
		        	
					double chargeCurrentAmperHours=0;
		        	if(responseCode==200){
		        		serialPortInputStream.read(buffer);
			        	double chargeCurrentUnprocessedHighByte = convertByteToDouble(buffer);
			        	
			        	//logger.debug("chargeCurrentUnprocessedLowByte=" + chargeCurrentUnprocessedLowByte + " chargeCurrentUnprocessedHighByte=" + chargeCurrentUnprocessedHighByte);
			        	double total = chargeCurrentUnprocessedLowByte + chargeCurrentUnprocessedHighByte*256;
			 			 chargeCurrentAmperHours = round(total*chargeCurrentFactor,2);
			 		//	//logger.debug("getTotalChargeAmpHoursForToday charge buffer+" + buffer + " chargeCurrentUnprocessed=" + chargeCurrentUnprocessed +" chargeCurrentAmperHours= " + chargeCurrentAmperHours);
		        	}else{
		 				logger.debug("PLA-"+"getTotalChargeAmpHoursForToday, returning 0 because response code was " + responseCode);
		 				//logger.debug("getTotalChargeAmpHoursForToday, returning 0 because response code was " + responseCode);	
		 			}
					return chargeCurrentAmperHours;
				} catch( IOException e ) {
					e.printStackTrace();
					StringWriter sw = new StringWriter();
					PrintWriter pw = new PrintWriter(sw);
					e.printStackTrace(pw);
					logger.debug("PLA-"+sw.toString());
					//logger.debug(sw.toString());
				}
				
				return -1;
	}

	public double getMaxBatVoltageToday() {
		// TODO Auto-generated method stub
		
				try {
				//	//logger.debug("about to getMaxBatVoltageToday");
					
					//
					// for pla
					//
					serialPortOutputStream.write( 20 );
					serialPortOutputStream.write( 182 );
					serialPortOutputStream.write( 0 );
					serialPortOutputStream.write( 206 );
					serialPortOutputStream.write( 4 );
					
					serialPortOutputStream.flush();
					
					
					byte[] buffer = new byte[2];
					//logger.debug("point 3c maximum voltage");
					serialPortInputStream.read(buffer);
					int responseCode = convertByteToInt(buffer);
		        	//logger.debug("getMaxBatVoltageToday responseCode:" + responseCode);
		        	double voltage=0;
		        	if(responseCode==200){
		        		serialPortInputStream.read(buffer);
			        	int voltageUnprocessed = convertByteToInt(buffer);
			        	
			 			voltage = round(0.1*voltageUnprocessed*voltageSystemCorrectorFactor,2);
			 			//logger.debug("getMaxBatVoltageToday voltage= " + voltage);			 		//	//logger.debug("getTotalChargeAmpHoursForToday charge buffer+" + buffer + " chargeCurrentUnprocessed=" + chargeCurrentUnprocessed +" chargeCurrentAmperHours= " + chargeCurrentAmperHours);
		        	}else{
		 				logger.debug("PLA-"+"getMaxBatVoltageToday, returning 0 because response code was " + responseCode);
		 				//logger.debug("getMaxBatVoltageToday, returning 0 because response code was " + responseCode);	
		 			}
		        	
		        	
		 					        	
					return voltage;
				} catch( IOException e ) {
					e.printStackTrace();
					StringWriter sw = new StringWriter();
					PrintWriter pw = new PrintWriter(sw);
					e.printStackTrace(pw);
					logger.debug("PLA-"+sw.toString());
					//logger.debug(sw.toString());
				}
			
		return 0;
	}

	public double getMinBatVoltageToday() {
		// TODO Auto-generated method stub
		try {
			//	//logger.debug("about to getMaxBatVoltageToday");
				
				//
				// for pla
				//
				serialPortOutputStream.write( 20 );
				serialPortOutputStream.write( 183 );
				serialPortOutputStream.write( 0 );
				serialPortOutputStream.write( 207 );
				serialPortOutputStream.write( 4 );
				
				serialPortOutputStream.flush();
				
				
				byte[] buffer = new byte[2];
				//logger.debug("point 3c min voltage");
				serialPortInputStream.read(buffer);
				int responseCode = convertByteToInt(buffer);
	        	//logger.debug("getMinBatVoltageToday responseCode:" + responseCode);
	        	double voltage=0;
	        	if(responseCode==200){
		        	serialPortInputStream.read(buffer);
		        	int voltageUnprocessed = convertByteToInt(buffer);
		        	voltage = round(0.1*voltageUnprocessed*voltageSystemCorrectorFactor,2);
		 			//logger.debug("getMinBatVoltageToday voltage= " + voltage);
	        	}else{
	 				logger.debug("PLA-"+"getMinBatVoltageToday, returning 0 because response code was " + responseCode);
	 				//logger.debug("getMinBatVoltageToday, returning 0 because response code was " + responseCode);	
	 			}
	        	
	        	
				return voltage;
			} catch( IOException e ) {
				e.printStackTrace();
				StringWriter sw = new StringWriter();
				PrintWriter pw = new PrintWriter(sw);
				e.printStackTrace(pw);
				logger.debug("PLA-"+sw.toString());
				//logger.debug(sw.toString());
			}
		
	return 0;
	}

	
	// Instrumentation only, added 2026-07-25 to find out whether the ongoing
	// Hypothalamus RSS growth on Ra is coming from the write side (5x write(int) +
	// flush() per command, ~25-30 native calls/pulse across the 5 data points below)
	// rather than the read side, whose leak-suspect available() call was already
	// removed on 2026-07-15 without the growth actually stopping. Reads
	// /proc/self/status directly (no native library involved), so this cannot itself
	// be the thing it's trying to measure. Remove once the write-path hypothesis is
	// confirmed or ruled out.
	private static long getProcessRssKb() {
		try {
			for (String line : java.nio.file.Files.readAllLines(java.nio.file.Paths.get("/proc/self/status"))) {
				if (line.startsWith("VmRSS:")) {
					String digits = line.replaceAll("[^0-9]", "");
					return digits.isEmpty() ? -1 : Long.parseLong(digits);
				}
			}
		} catch (IOException e) {
			// instrumentation only, never let it break the actual read/write path
		}
		return -1;
	}

	public static int readInputStreamWithTimeout(InputStream is, byte[] b, int timeoutMillis)
		     throws IOException  {
		     int bufferOffset = 0;
		     long maxTimeMillis = System.currentTimeMillis() + timeoutMillis;
		     while (System.currentTimeMillis() < maxTimeMillis && bufferOffset < b.length) {
		         // No is.available() call here on purpose. The port is configured
		         // TIMEOUT_READ_SEMI_BLOCKING (see PLSeriesMicroController.initializeSerialComm()),
		         // so read() already blocks until at least one byte is available (or its own
		         // timeout elapses) and returns however much showed up -- available() was a second,
		         // redundant native/JNI call every iteration that told us nothing read() doesn't
		         // already give us. Halving native call volume this way is the actual fix for the
		         // steady ~2MB/pulse native memory growth: the earlier 10ms busy-spin throttle
		         // (see git history) cut wasted empty-poll iterations but left this per-iteration
		         // available()+read() pair intact on every productive call, which is why the leak
		         // rate was unchanged after that fix -- it was never the busy-spinning that leaked,
		         // it was this call pair itself, at native-layer request volume unrelated to pacing.
		         //
		         // Tradeoff: the serial port's own read timeout (30s, same config line above) is
		         // longer than the ~6s budget most callers pass as timeoutMillis. In the normal case
		         // read() returns quickly once data shows up, same as before. But if the hardware
		         // goes completely silent (not just slow), this blocking read() can't be preempted
		         // by the maxTimeMillis check below mid-call, so a single attempt can now take up to
		         // the port's full 30s instead of the caller's intended ~6s. Accepted tradeoff -- see
		         // conversation 2026-07-15.
		         int readResult = is.read(b, bufferOffset, b.length - bufferOffset);
		         if (readResult == -1) break;
		         bufferOffset += readResult;
		         if (readResult == 0) {
		             break;
		         }
		     }
		     return bufferOffset;
		 }
	
	public static double round(double value, int places) {
	    if (places < 0) throw new IllegalArgumentException();

	    BigDecimal bd = new BigDecimal(value);
	    bd = bd.setScale(places, RoundingMode.HALF_UP);
	    return bd.doubleValue();
	}
	
	public int convertByteToInt(byte[] b)
	{           
		ByteBuffer buffer = ByteBuffer.wrap(b);
		buffer.order(ByteOrder.nativeOrder());  // if you want little-endian
		int result = buffer.getShort();  
		return result;
	}
	public double convertByteToDouble(byte[] b)
	{           
		ByteBuffer buffer = ByteBuffer.wrap(b);
		buffer.order(ByteOrder.nativeOrder());  // if you want little-endian
		double result = buffer.getShort();  
		return result;
	}
	
	
	
	
}
