package com.teleonome.framework.hypothalamus;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.Vector;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.denome.DenomeUtils;
import com.teleonome.framework.denome.Identity;
import com.teleonome.framework.denome.MutationIdentity;
import com.teleonome.framework.exception.InvalidDenomeException;
import com.teleonome.framework.exception.InvalidMutation;
import com.teleonome.framework.exception.PersistenceException;
import com.teleonome.framework.microcontroller.MicroController;
import com.teleonome.framework.microcontroller.annabellemicrocontroller.AnnabelleReader;
import com.teleonome.framework.mnemosyne.MnemosyneManager;
import com.teleonome.framework.network.NetworkUtilities;
import com.teleonome.framework.utils.Utils;

class MappedBusThread extends Thread{
	/**
	 * 
	 */
	private final Hypothalamus hypothalamus;
	String busId="PulseGenerator";
	boolean waitingForConfirmReboot=false;
	boolean waitingForConfirmShutdown=false;
	boolean waitingForConfirmKillPulse=false;
	volatile boolean keepRunning=true;  // volatile: set by PulseThread, read by AnnabelleReader's stop check (2026-12-19)
	BufferedReader input=null;
	BufferedWriter output=null;
	Logger logger=null;
	JSONObject lastPulseJSONObject;
	//
	// Microcontroller reset diagnostics, added 2026-10-05. Serial (AnnabelleReader)
	// boards may append "ResetInfo=<reason>,<bootCount>,<prevUptimeSeconds>,<uptimeSeconds>"
	// (prevUptimeSeconds=-1 when unknown) as a "|"- or "#"-delimited segment of their
	// AsyncData terminator line -- see recordMicrocontrollerResetInfo(). Static so
	// the last-seen uptime survives this thread being recreated between pulses;
	// an uptime lower than the last one seen means the board reset in between.
	//
	static final String RESET_INFO_KEY = "ResetInfo";
	// Optional "|Crash=<date>;<panic reason>;<task>;<pc>;<backtrace>;<elf sha prefix>" segment after
	// ResetInfo: the board's last panic, read from its core dump at boot (Annabelle.ino recordCoreDump).
	static final String CRASH_KEY = "Crash";
	static final String RESET_INFO_DENECHAIN_NAME = TeleonomeConstants.DENECHAIN_MICROCONTROLLER_RESET_INFO;
	private static final Map<String, Long> lastUptimeSecondsByMicroController = new HashMap<String, Long>();
	private static final Map<String, JSONObject> resetInfoDeneByMicroController = new HashMap<String, JSONObject>();
	public MappedBusThread(Hypothalamus h){
		hypothalamus = h;
		keepRunning=true;
		logger = logger.getLogger(getClass());
	}

	public synchronized void setKeepRunning(boolean b){
		if(b)logger.info("Async Cycle requested to start");
		else logger.info("Async Cycle requested to stop");
		keepRunning=b;
		waitingForConfirmReboot=false;
		waitingForConfirmShutdown=false;
	}



	public void run(){
		MicroController aMicroController=null;
		String  dataPayload = null;
		//Vector commandsToExecuteVector;

		//OutputStreamWriter output=null;

		/*
			try {
				output = new OutputStreamWriter(serialPort.getOutputStream());
			} catch (IOException e1) {
				// TODO Auto-generated catch block
				e1.printStackTrace();
			}
		 */

		hypothalamus.aDenomeManager.storeLifeCycleEvent(TeleonomeConstants.LIFE_CYCLE_EVENT_START_ASYNCHRONOUS_CYCLE, System.currentTimeMillis(), TeleonomeConstants.LIFE_CYCLE_EVENT_ASYNCHRONOUS_VALUE);


		String command=null;
		String commandCode="";
		String commandCodeType="";

		String[] tokens;
		String microControllerPointer;
		CommandRequest aCommandRequest=null ;
		JSONObject dataPayloadJSONObject = null;
		boolean goodCommandCode=false;
		int lastBadCodeCommandId=-1;
		String clientIp;
		//
		// Before going into the loop, processed this teleonome's remembered words
		//
		try {
			logger.debug("about to do rememberedwords for teleonome");
			processRememberedWords();
		} catch (InvalidDenomeException e2) {
			// TODO Auto-generated catch block
			logger.warn(Utils.getStringException(e2));
		}
		boolean commandCodeVerified;
		//
		// this while loop runs for the duration of the asynccycle
		// and it consists of three parts which are repeated for every 
		// micrcontroller
		// First it checks for mutation generating events coming from the microcontroller like faults and timers
		//  these mutations then create commands
		// Second it processes all the commands in the database waiting to be executed
		// Third it get AsyncData
		//
		//
		ArrayList<String> mutationCommands;

		JSONArray mcuEvents;
		Vector telepathons;
		JSONObject eventJSONObject, telepathon, mcuEventsJSONObject;
		String eventDataStructure;
		int adjustedIndex;
		DateTimeFormatter timeStampformatter = DateTimeFormatter.ofPattern(TeleonomeConstants.MNEMOSYNE_TIMESTAMP_FORMAT);
		LocalDateTime currentTime = LocalDateTime.now();
		currentTime.format(timeStampformatter);
		DateTimeFormatter timeformatter = DateTimeFormatter.ofPattern(TeleonomeConstants.MNEMOSYNE_TIME_FORMAT);
		currentTime.format(timeformatter);
		String eventListPointer;
		JSONObject microControllerDene;
		boolean hasUserCommands=false;
		Object o;
		stop:
			while(keepRunning){

				command=null;
				commandCode="";
				commandCodeType="";
				goodCommandCode=false;

				clientIp="127.0.0.1";				
				String messageToSend;
				int counter=0;
				int maxCounter=3;
				boolean keepGoing=true;
				if(!keepRunning) {
					break stop;
				}



				for(Enumeration en=hypothalamus.microControllerPointerMicroControllerIndex.keys();en.hasMoreElements();){
					microControllerPointer = (String)en.nextElement();
					aMicroController = (MicroController)hypothalamus.microControllerPointerMicroControllerIndex.get(microControllerPointer);
					mutationCommands = new ArrayList();
					hasUserCommands=false;
					try {
						microControllerDene = hypothalamus.aDenomeManager.getDeneByIdentity(new Identity(microControllerPointer));
						o = hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(microControllerDene, "Has FaultData", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
						if(o !=null && o instanceof Boolean && ((Boolean)o))mutationCommands.add("FaultData");

						o = hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(microControllerDene, "Has TimerStatus", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
						if(o !=null && o instanceof Boolean && ((Boolean)o))mutationCommands.add("TimerStatus");

						o = hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(microControllerDene, "Has UserCommands", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
						if(o !=null && o instanceof Boolean && ((Boolean)o))hasUserCommands=true;


					} catch (InvalidDenomeException e3) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e3));
					}
					//
					// Process User Commands
					//

					if(hasUserCommands) {
						logger.debug("starting the usar commands" );

						try {

							output = aMicroController.getWriter();
							logger.debug("requesting " + TeleonomeConstants.USER_COMMAND);
							output.write(TeleonomeConstants.USER_COMMAND,0,TeleonomeConstants.USER_COMMAND.length());

							output.flush();

							input = aMicroController.getReader();
							//String inputLine=getInputLine( input);
							boolean ready = false;
							do{
								try {
									Thread.sleep(1000);
								} catch (InterruptedException e) {
									// TODO Auto-generated catch block
									e.printStackTrace();
								}
								ready = input.ready();
							}while(!ready);

							keepGoing=true;
							if(ready){
								//   logger.debug("about to call readline");
								String inputLine = "";
								do {
									inputLine = input.readLine();
									logger.info(aMicroController.getName()  + " was sent=" + TeleonomeConstants.USER_COMMAND + " received=" + inputLine);
									try {
										Thread.sleep(500);
									} catch (InterruptedException e) {
										// TODO Auto-generated catch block
										e.printStackTrace();
									}
									if(inputLine.startsWith("Ok")) {
										keepGoing=false;
									}else {
										keepGoing=true;
										if(inputLine.equals(TeleonomeConstants.COMMAND_REBOOT)){
											//if(waitingForConfirmReboot){
											output = aMicroController.getWriter();
											output.write(TeleonomeConstants.COMMAND_REBOOTING);
											output.flush();
											logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
											Runtime.getRuntime().exec("sudo reboot");
											waitingForConfirmReboot=false;
										}else if(inputLine.equals(TeleonomeConstants.COMMAND_SHUTDOWN)){
											//								if(waitingForConfirmShutdown){
											output = aMicroController.getWriter();
											output.write(TeleonomeConstants.COMMAND_SHUTINGDOWN);
											output.flush();
											logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
											Runtime.getRuntime().exec("sudo shutdown -h now");
											waitingForConfirmShutdown=false;
										}else {
											//
											// if we are here is because is a device specific user command
											// these user commands will come from physical buttons attached
											// to the micro controller therefore there is no code
											// 
											// UserCommand#MutationToExecute#DataTarget#Data
											//
											// for example: 
											//    mutation Name= MusicPlayerAction
											//    dataTarget=@On Load:Update Action Command:Update Action Command
											//    data="SetVolume#45";
											//
											tokens = inputLine.split("#");
											String mutationName=tokens[1];
											String dataTarget = tokens[2];
											String data = tokens[3];	
											//
											// create the commandRequest
											//
											dataPayloadJSONObject = new JSONObject();
											if(data!=null && !data.equals("")) {
												JSONObject payLoadJSONObject = new JSONObject();
												try {
													dataPayloadJSONObject.put("Mutation Name",mutationName);
													dataPayloadJSONObject.put("Payload", payLoadJSONObject);
													JSONArray updatesArray = new JSONArray();
													payLoadJSONObject.put("Updates"	, updatesArray);
													JSONObject updateJSONObject =  new JSONObject();
													
//													updateJSONObject.put("Target","@On Load:Update Actuator Command Code True Expression:Update Actuator Command Code True Expression");
//													updateJSONObject.put("Value","TurnOnWithTimer#" + timerMinutes + "#" + timerType);
//													updatesArray.put(updateJSONObject);

													updateJSONObject.put(TeleonomeConstants.MUTATION_PAYLOAD_UPDATE_TARGET,dataTarget);
													updateJSONObject.put(TeleonomeConstants.MUTATION_PAYLOAD_VALUE ,data);
													updatesArray.put(updateJSONObject);
												} catch (JSONException e) {
													// TODO Auto-generated catch block
													logger.warn(Utils.getStringException(e));
												}
												logger.debug("line 274 dataPayloadJSONObject=" + dataPayloadJSONObject);
											}
											

											
											boolean restarRequired=false;
											clientIp="127.0.0.1";
											commandCode="";
											JSONObject aCommandRequestJSONObject = hypothalamus.aDBManager.requestCommandToExecute(mutationName,commandCode,TeleonomeConstants.TELEONOME_SECURITY_CODE, dataPayloadJSONObject.toString(), clientIp, restarRequired);	
											logger.debug("line 276 user command as request= " + aCommandRequestJSONObject);
											
											if(aCommandRequestJSONObject!=null){
												
												if(mutationName!=null && !mutationName.equals("") ){
													logger.debug("line 288  to execute mutationName=" + mutationName);
													
													//
													// if there is a payload, apply it to the mutation
													// re save the denome
													// so that when it is executed below, the mutation to be executed 
													// will have the updated data
													JSONObject  mutationJSONObject=null;
													

													if(dataPayloadJSONObject!=null){
														try {
															mutationJSONObject = hypothalamus.aDenomeManager.injectPayloadIntoStateMutation(dataPayloadJSONObject);
															
														} catch (InvalidMutation e) {
															// TODO Auto-generated catch block
															logger.warn(Utils.getStringException(e));
														}catch (IOException e) {
															// TODO Auto-generated catch block
															logger.warn(Utils.getStringException(e));
														}

													}else {
														mutationJSONObject = hypothalamus.aDenomeManager.readImmediateMutation(command);
													}

													//
													// flag that we are starting a mutation
													hypothalamus.mutationIsInEffect=true;
													
													JSONArray actuatorLogicProcessingDeneJSONArray = new JSONArray();
													//JSONObject mutationAttributeJSONObject=null;
													try {
														
														logger.info("line 322 mutationJSONObject " + mutationJSONObject);
														if(mutationJSONObject!=null){
															hypothalamus.executeMutation(mutationJSONObject);
														}
													} catch (InvalidMutation e) {
														// TODO Auto-generated catch block
														logger.warn(Utils.getStringException(e));
													} catch (InvalidDenomeException e1) {
														// TODO Auto-generated catch block
														logger.warn(Utils.getStringException(e1));
													} catch (JSONException e) {
														// TODO Auto-generated catch block
														logger.warn(Utils.getStringException(e));
													}

													//
													// which means that whatever Denome editing has already ocurred
													// therefore save it to disk so that the webserver can read it
													//
													hypothalamus.aDenomeManager.writeDenomeToDisk(true);
													//
													// now store the mutation in the database
													// as a MutationEvent
													//
													if(mutationJSONObject!=null){
														try {
															JSONObject mutationEventJSONObject = hypothalamus.aDenomeManager.createMutationEventFromMutation( mutationJSONObject, actuatorLogicProcessingDeneJSONArray);
															hypothalamus.aDenomeManager.storeMutationEvent(mutationEventJSONObject);
														} catch (PersistenceException e) {
															// TODO Auto-generated catch block
															logger.warn(Utils.getStringException(e));
														}
													}
													//
													// and update the database
													logger.debug("about to mark commandrequest as cmpleted, " + aCommandRequestJSONObject.getInt("id"));
													JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandCompleted(aCommandRequestJSONObject.getInt("id"));
													hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
													
													//
													// End oF Executing the Command
													//
													hypothalamus.mutationIsInEffect=false;
												}
											}
										}
									}
								}while(keepGoing );
								input.close();
								output.close();
							}
						}catch(Exception e) {
							hypothalamus.mutationIsInEffect=false;
						}

					}
					//
					// Process Events
					//
					telepathons  = hypothalamus.aDenomeManager.getTelepathonsByMicroControllerPointerByExecutionPosition(microControllerPointer);
					logger.debug("Checking for " + telepathons.size()+ " telepathns events coming from  " + aMicroController.getName());
					//	hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_ASYNC_CYCLE_UPDATE, "Checking for faults coming from  " + aMicroController.getName());
					if(telepathons.size()>0) {
						//
						//
						try {
							for(int k=0;k<telepathons.size();k++) {
								telepathon=(JSONObject) telepathons.elementAt(k);
								eventListPointer = (String) hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordTypeFromDene(telepathon, TeleonomeConstants.DENEWORD_TYPE_TELEPATHON_EVENT_LIST_POINTER, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
								//
								// get events
								//
								mcuEventsJSONObject = hypothalamus.aDenomeManager.getDeneByIdentity(new Identity(eventListPointer));
								mcuEvents = hypothalamus.aDenomeManager.getAllDeneWordAttributeByDeneWordTypeFromDene(mcuEventsJSONObject, TeleonomeConstants.DENEWORD_TYPE_EVENT_DEFINITION, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
								for(int l=0;l<mcuEvents.length();l++) {
									eventJSONObject = (JSONObject) mcuEvents.get(l);
									eventDataStructure = (String) hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordTypeFromDene(eventJSONObject, TeleonomeConstants.DENEWORD_TYPE_EVENT_DATA_STRUCTURE, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
									//									//
									// send message and process data
									//
									messageToSend = "GetEventRecords#"+eventDataStructure;
									output = aMicroController.getWriter();
									logger.debug("requesting " + messageToSend);
									output.write(messageToSend,0,messageToSend.length());
									try {
										Thread.sleep(1000);
									} catch (InterruptedException e) {
										// TODO Auto-generated catch block
										e.printStackTrace();
									}
									output.flush();

									input = aMicroController.getReader();
									//String inputLine=getInputLine( input);
									boolean ready = input.ready();
									logger.debug("line 84 input.ready()=" + ready);
									keepGoing=true;
									if(ready){
										//   logger.debug("about to call readline");
										String inputLine = "";
										do {
											inputLine = input.readLine();
											logger.info(aMicroController.getName()  + " was sent=" + messageToSend + " received=" + inputLine);
											try {
												Thread.sleep(500);
											} catch (InterruptedException e) {
												// TODO Auto-generated catch block
												e.printStackTrace();
											}
											if(inputLine.startsWith("Ok")  || inputLine.startsWith("Failure")) {
												keepGoing=false;
											}else {
												keepGoing=true;
												//
												// now process the event by parsing the inputLine 
												// 
												//
												if(inputLine.length()>0){
													try{
														processEvent( eventJSONObject , inputLine) ;											
													}catch (InvalidDenomeException e1) {
														// TODO Auto-generated catch block
														logger.warn(Utils.getStringException(e1));
													}
												}
											}
										}while(keepGoing );

										input.close();
										output.close();
									}
								}
							}
							
							//
							// save the denome to the drive
							hypothalamus.aDenomeManager.writeDenomeToDisk(true);
							
						}catch(IOException e) {
							logger.warn(Utils.getStringException(e));
						} catch (InvalidDenomeException e2) {
							// TODO Auto-generated catch block
							logger.warn(Utils.getStringException(e2));
						} 
					}
					
					//
					// End of Events
					//

					//
					// now do the mutation commands
					//
					logger.debug("line 474 starting the mutation commands witjh " + mutationCommands.size() + " to execute");
					for(int k=0;k<mutationCommands.size();k++) {
						try {
							messageToSend = mutationCommands.get(k);
							output = aMicroController.getWriter();
							logger.debug("requesting " + messageToSend);
							output.write(messageToSend,0,messageToSend.length());

							output.flush();

							input = aMicroController.getReader();
							//String inputLine=getInputLine( input);
							boolean ready = false;
							do{
								try {
									Thread.sleep(1000);
								} catch (InterruptedException e) {
									// TODO Auto-generated catch block
									e.printStackTrace();
								}
								ready = input.ready();
							}while(!ready);
							logger.debug("line 136 input.ready()=" + ready);
							keepGoing=true;
							if(ready){
								//   logger.debug("about to call readline");
								String inputLine = "";
								do {
									inputLine = input.readLine();
									logger.info(aMicroController.getName()  + " was sent=" + mutationCommands.get(k) + " received=" + inputLine);
									try {
										Thread.sleep(500);
									} catch (InterruptedException e) {
										// TODO Auto-generated catch block
										e.printStackTrace();
									}
									if(inputLine.startsWith("Ok")|| inputLine.startsWith("Fault") || inputLine.startsWith("Failure")) {
										keepGoing=false;
									}else {
										keepGoing=true;
										counter++;
										if(counter>maxCounter) {
											keepGoing=false;
											inputLine="";
										}
									}
								}while(keepGoing );

								input.close();
								output.close();

								//if(!inputLine.equals("")){
								if(inputLine.startsWith(TeleonomeConstants.COMMAND_FAULT)){
									//
									// a fault is a tokenized string separated with #
									// token 0 is the word fault
									// token 1 is the type f mutation
									// token 2 is the name of the mutation to be executed
									// token 3 is the commandCode for the command about the fault
									// token 4 is the payload for the command about the fault


									tokens = inputLine.split("#");
									String mutationType=tokens[1];
									command=tokens[2];
									//password = tokens[3];
									commandCode = tokens[3];

									String faultDataTarget = tokens[4];
									String faultData = "";
									if(tokens.length>5)faultData=tokens[5];
									logger.info("line 546 faultDataTarget=" + faultDataTarget + " faultData="+ faultData);

									if(mutationType.equals(TeleonomeConstants.WPS_ALERT)) {
										hypothalamus.aDenomeManager.storeLifeCycleEvent(TeleonomeConstants.LIFE_CYCLE_EVENT_MOTHER_ALERT_WPS, System.currentTimeMillis(), TeleonomeConstants.LIFE_CYCLE_EVENT_ALERT_WPS_VALUE);
										hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_PULSE_STATUS_INFO, TeleonomeConstants.WPS_ALERT);

									}else {
										//
										// now create a pathology dene
										//

										String pathologyCause = mutationType;
										String pathologyName = TeleonomeConstants.PATHOLOGY_DENE_MICROCONTROLLER_FAULT;
										String pathologyLocation = new Identity(hypothalamus.aDenomeManager.getDenomeName(),TeleonomeConstants.NUCLEI_INTERNAL, TeleonomeConstants.DENECHAIN_SENSORS,TeleonomeConstants.PATHOLOGY_LOCATION_MICROCONTROLLER  ).toString();
										Vector extraDeneWords = new Vector();

										JSONObject pathologyDeneDeneWord;
										try {
											pathologyDeneDeneWord = Utils.createDeneWordJSONObject(TeleonomeConstants.SENSOR_VALUE_RANGE_MAXIMUM, ""+faultData ,null,"double",true);
											extraDeneWords.addElement(pathologyDeneDeneWord);
											hypothalamus.aDenomeManager.addFaultPathologyDene(microControllerPointer,pathologyName,  pathologyCause,  pathologyLocation,  extraDeneWords);

										} catch (JSONException e) {
											// TODO Auto-generated catch block
											logger.warn(Utils.getStringException(e));
										}
										logger.debug("Created pathology dene");
									}


									dataPayloadJSONObject = new JSONObject();
									JSONObject payLoadJSONObject = new JSONObject();
									try {
										dataPayloadJSONObject.put("Mutation Name",command);
										dataPayloadJSONObject.put("Payload", payLoadJSONObject);
										JSONArray updatesArray = new JSONArray();
										payLoadJSONObject.put("Updates"	, updatesArray);
										JSONObject updateJSONObject =  new JSONObject();
										updateJSONObject.put(TeleonomeConstants.MUTATION_PAYLOAD_UPDATE_TARGET,faultDataTarget);
										updateJSONObject.put(TeleonomeConstants.MUTATION_PAYLOAD_VALUE ,mutationType + ":" + faultData);
										updatesArray.put(updateJSONObject);
									} catch (JSONException e) {
										// TODO Auto-generated catch block
										logger.warn(Utils.getStringException(e));
									}

									//
									// create the commandRequest
									//
									// for now assume that you will not need to restart
									// that might change latter
									boolean restarRequired=false;
									JSONObject commandRequestJSONObject = hypothalamus.aDBManager.requestCommandToExecute(command,commandCode,TeleonomeConstants.TELEONOME_SECURITY_CODE, dataPayloadJSONObject.toString(), clientIp, restarRequired);	
									logger.debug("Received Fault, mutationType:" + mutationType + " command:" + command + " commandRquestId=" + commandRequestJSONObject.getInt("id"));;








								}else if(inputLine.startsWith(TeleonomeConstants.TIMER_FINISHED)){
									//
									// token 0 is the word TimerFinished
									// token 1 is the name of the mutation to be executed
									// token 2 is the commandCode
									// token 3 is the econds the timer run for the command about the fault
									logger.debug("line 612 inputLine=" + inputLine);

									tokens = inputLine.split("#");
									command=tokens[1];
									command=tokens[2];
									int secondsRunning = Integer.parseInt(tokens[3]);
									String extraData = tokens[4];
									String updatetDataTarget = tokens[5];
									logger.debug("line 617 command=" + command + " secondsRunning=" + secondsRunning + " extraData="+ extraData + " updatetDataTarget=" + updatetDataTarget);



									dataPayloadJSONObject = new JSONObject();

									JSONObject payLoadJSONObject = new JSONObject();
									try {
										dataPayloadJSONObject.put("Mutation Name",command);

										dataPayloadJSONObject.put("Payload", payLoadJSONObject);
										JSONArray updatesArray = new JSONArray();
										payLoadJSONObject.put("Updates"	, updatesArray);

										JSONObject updateJSONObject =  new JSONObject();
										updateJSONObject.put("Target",updatetDataTarget);
										updateJSONObject.put("Value" ,  "Timer Finished:" + secondsRunning + " seconds");
										updatesArray.put(updateJSONObject);




									} catch (JSONException e) {
										// TODO Auto-generated catch block
										Utils.getStringException(e);

									}

									//
									// create the commandRequest
									//
									//
									// for now assume that you will not need to restart
									// that might change latter
									boolean restarRequired=false;
									JSONObject commandRequestJSONObject = hypothalamus.aDBManager.requestCommandToExecute(command,commandCode,TeleonomeConstants.TELEONOME_SECURITY_CODE, dataPayloadJSONObject.toString(), clientIp, restarRequired);	
									logger.debug("line 650 Received Timer Ended,  command:" + command + " commandRquestId=" + commandRequestJSONObject.getInt("id"));
								}else if(inputLine.equals(TeleonomeConstants.COMMAND_REBOOT)){
									//if(waitingForConfirmReboot){
									output = aMicroController.getWriter();
									output.write(TeleonomeConstants.COMMAND_REBOOTING);
									output.flush();
									logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
									Runtime.getRuntime().exec("sudo reboot");

									waitingForConfirmReboot=false;
									//}else{
									//								logger.debug("not waitingForConfirmReboot =" + inputLine);
									//
									//								output = aMicroController.getWriter();
									//								output.write(TeleonomeConstants.COMMAND_CONFIRM_REBOOT);
									//								output.flush();
									//								waitingForConfirmReboot=true;
									//								waitingForConfirmShutdown=false;
									//								waitingForConfirmKillPulse=false;
									//								}
								}else if(inputLine.equals(TeleonomeConstants.COMMAND_SHUTDOWN)){
									//								if(waitingForConfirmShutdown){
									output = aMicroController.getWriter();
									output.write(TeleonomeConstants.COMMAND_SHUTINGDOWN);
									output.flush();
									logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
									Runtime.getRuntime().exec("sudo shutdown -h now");

									waitingForConfirmShutdown=false;
									//								}else{
									//									output = aMicroController.getWriter();
									//									output.write(TeleonomeConstants.COMMAND_CONFIRM_SHUTDOWN);
									//									output.flush();
									//									waitingForConfirmShutdown=true;
									//									waitingForConfirmReboot=false;
									//									waitingForConfirmKillPulse=false;
									//								}
								}else if(inputLine.equals(TeleonomeConstants.COMMAND_SHUTDOWN_ENABLE_HOST)){
									output = aMicroController.getWriter();
									output.write(TeleonomeConstants.COMMAND_SHUTINGDOWN);
									output.flush();
									logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
									try {
										Utils.executeCommand("sudo sh hostmode.sh");
										Utils.executeCommand("sudo shutdown -h now");
										//Runtime.getRuntime().exec("sudo shutdown -h now");

										waitingForConfirmShutdown=false;
									} catch (InterruptedException e) {
										// TODO Auto-generated catch block
										e.printStackTrace();
									}


								}else if(inputLine.equals(TeleonomeConstants.COMMAND_SHUTDOWN_ENABLE_NETWORK)){
									output = aMicroController.getWriter();
									output.write(TeleonomeConstants.COMMAND_SHUTINGDOWN);
									output.flush();
									logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
									try {

										int numberOfAvailableWifiAdapters = NetworkUtilities.getNumberOfAvailableWifiAdapters();
										if(numberOfAvailableWifiAdapters==2) {
											Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/network_with_internal_mode.sh " );
										}else {
											Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/networkmode.sh " );
										}



										Utils.executeCommand("sudo shutdown -h now");
										//Runtime.getRuntime().exec("sudo shutdown -h now");

										waitingForConfirmShutdown=false;
									} catch (InterruptedException e) {
										// TODO Auto-generated catch block
										e.printStackTrace();
									}


								}else if(inputLine.equals(TeleonomeConstants.COMMAND_REBOOT_ENABLE_NETWORK)){
									//								output = aMicroController.getWriter();
									//								output.write(TeleonomeConstants.COMMAND_REBOOTING);
									//								output.flush();
									//								
									logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
									try {

										int numberOfAvailableWifiAdapters = NetworkUtilities.getNumberOfAvailableWifiAdapters();
										if(numberOfAvailableWifiAdapters==2) {
											Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/network_with_internal_mode.sh " );
										}else {
											Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/networkmode.sh " );
										}


										Utils.executeCommand("sudo rebooot");

										waitingForConfirmShutdown=false;
									} catch (InterruptedException e) {
										// TODO Auto-generated catch block
										e.printStackTrace();
									}


								}else if(inputLine.equals(TeleonomeConstants.COMMAND_REBOOT_ENABLE_HOST)){
									//								output = aMicroController.getWriter();
									//								output.write(TeleonomeConstants.COMMAND_REBOOTING);
									//								output.flush();
									logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
									try {
										Utils.executeCommand("sudo sh hostmode.sh");
										Utils.executeCommand("sudo rebooot");

										waitingForConfirmShutdown=false;
									} catch (InterruptedException e) {
										// TODO Auto-generated catch block
										e.printStackTrace();
									}


								}else if(inputLine.equals(TeleonomeConstants.COMMAND_KILL_PULSE)){
									//	if(waitingForConfirmKillPulse){
									//									output = aMicroController.getWriter();
									//									output.write(TeleonomeConstants.COMMAND_STOPPING_PULSE);
									//									output.flush();
									logger.debug("receive from microcontrolle a pushbutton r =" + inputLine);
									System.exit(0);

									waitingForConfirmKillPulse=false;
									//								}else{
									//									output = aMicroController.getWriter();
									//									output.write(TeleonomeConstants.COMMAND_CONFIRM_STOP_PULSE);
									//									output.flush();
									//									waitingForConfirmShutdown=false;
									//									waitingForConfirmReboot=false;
									//									waitingForConfirmKillPulse=true;
									//								}
								}else {
									logger.debug("skipping it ");
								}
								if(input!=null)input.close();
								if(output!=null)output.close();


							}else {
								logger.debug("Closing input because is not ready");
								if(input!=null)input.close();
								if(output!=null)output.close();
							}

						} catch (IOException e) {
							logger.warn(Utils.getStringException(e));	
						}
					}
				}


				//hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_ASYNC_CYCLE_UPDATE, "Starting Commands  ");
				if(!keepRunning) {
					break stop;
				}

				//
				//
				// SECOND - execute all commands stored in the databse that need to be executed;
				//
				do {
					aCommandRequest = hypothalamus.aDenomeManager.getNextCommandToExecute();
					logger.debug("line 613 Executing Commands next command to execute= " + aCommandRequest);
					dataPayloadJSONObject = null;
					if(aCommandRequest!=null){
						command = aCommandRequest.getCommand();
						commandCodeType = aCommandRequest.getCommandCodeType();
						commandCode = aCommandRequest.getCommandCode();
						logger.info("command=" + command  +  " commandCode=" + commandCode + " commandCodeType=" + commandCodeType);
						if(commandCodeType!=null && commandCodeType.equals(TeleonomeConstants.TELEONOME_SECURITY_CODE)) {
							clientIp = aCommandRequest.getClientIp();
							commandCodeVerified=false;
							try {
								commandCodeVerified = hypothalamus.motherMicroController.verifyUserCommandCode(commandCode);
							} catch (IOException e1) {
								// TODO Auto-generated catch block
								logger.warn(Utils.getStringException(e1));
							}

							if(commandCodeVerified) {
								dataPayload = aCommandRequest.getDataPayload();
								logger.info("Executing command " + command  + " with dataPayload=" + dataPayload);
								//hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_ASYNC_CYCLE_UPDATE, "Executing command " + command);

								goodCommandCode=true;
								if(dataPayload!=null && !dataPayload.equals("")){
									try {
										dataPayloadJSONObject = new JSONObject(dataPayload);
									} catch (JSONException e) {
										// TODO Auto-generated catch block
										logger.warn(Utils.getStringException(e));
									}
								}
							}else {
								//
								// if we are here, the user code was wron
								// from the mother, or an invalid code from the originator
								//
								JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandAsBadCommandCode(aCommandRequest.getId(), TeleonomeConstants.COMMAND_REQUEST_INVALID_CODE);
								//hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
								logger.debug("COMMANDS CODE DO NOT MATCH commandResponseJSONObject=" + commandResponseJSONObject.toString(4));
								//hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_ASYNC_CYCLE_UPDATE, "COMMANDS CODE DO NOT MATCH");
								goodCommandCode=false;
								commandCode=null;
								command=null;
								// keep aCommandRequest non-null so the do-while goes on to the next queued
								// command: nulling it here ended the loop after one bad code, the queue then
								// drained one command per async cycle, codes aged past Annabelle's 15-minute
								// window and every later command failed too (2026-11-19, KillPulse id 1376).
								// Guard: if the mark did not stick (DB error) the same row would come back forever.
								if(aCommandRequest.getId()==lastBadCodeCommandId) {
									aCommandRequest=null;
								}else {
									lastBadCodeCommandId=aCommandRequest.getId();
								}

							}
						}

						if(aCommandRequest!=null && command!=null && !command.equals("")  && goodCommandCode){
							logger.debug("line 674about to execute aCommandRequest=" + aCommandRequest + " command " + command + " dataPayloadJSONObject=" + dataPayloadJSONObject);
							//executeCommand( aMicroController, input,  output,  command,  aCommandRequest,  dataPayloadJSONObject );
							executeCommand(  command,  aCommandRequest,  dataPayloadJSONObject );
							//
							// now that the command has been executed, set the to null
							//aCommandRequest=null;
							//command=null;
							hypothalamus.mutationIsInEffect=false;
						}
					}
				}while(aCommandRequest!=null);

				if(!keepRunning) {
					break stop;
				}

				//
				// Third get AsyncData
				// Single-mode microcontrollers are polled once per Async Cycle.
				// Continuous-mode microcontrollers are polled every iteration of the
				// inner while loop until PulseThread sets keepRunning=false.

				try {
					Thread.sleep(5000);
				} catch (InterruptedException e1) {
					e1.printStackTrace();
				}
				if(!keepRunning) {
					break stop;
				}
				String asyncData="AsyncData";
				logger.debug("Executing AsyncData");
				long asyncRequestDelayMillis=0;
				Set<String> asyncSingleDone = new HashSet<>();
				while(keepRunning) {
					boolean polledAny = false;
					for(Enumeration en=hypothalamus.microControllerPointerMicroControllerIndex.keys();en.hasMoreElements();){
						microControllerPointer = (String)en.nextElement();
						aMicroController = (MicroController)hypothalamus.microControllerPointerMicroControllerIndex.get(microControllerPointer);
						asyncRequestDelayMillis = aMicroController.getAsyncRequestMillisecondsDelay();
						logger.debug("AsyncCycle is processing " + aMicroController.getName()  + " asyncRequestDelayMillis=" + asyncRequestDelayMillis);
						if(!keepRunning) {
							break stop;
						}
						if(!aMicroController.isEnableAsyncUpdate()) continue;
						if(!aMicroController.isAsyncContinuous() && asyncSingleDone.contains(microControllerPointer)) continue;
						polledAny = true;

						String inputLine = "";
						keepGoing=true;
						boolean ready;
						counter=0;
						maxCounter=1;
						do {
							try {

								output = aMicroController.getWriter();
								input = aMicroController.getReader();

								//
								// Built up across both the AsyncDataCount and AsyncData blocks
								// below (added 2026-08-04, see conversation), then written to the
								// denome once, after both have run -- avoids writing the whole
								// denome to disk twice per microcontroller per cycle just for this.
								//
								JSONObject annabelleQueueStatusChain = null;
								Map<String, JSONObject> annabelleQueueStatusDeneByType = null;

								//
								// Ask how many data lines are coming before asking for the data
								// itself, so the reader can bound its wait instead of reading an
								// unknown-length response line by line and guessing when it's
								// done. Only AnnabelleReader understands this two-step protocol;
								// other microcontroller types just skip it and behave as before.
								// See conversation 2026-07-16 (ChinampaMonitor Hypothalamus hangs
								// -- AsyncData can legitimately emit one line per queued record
								// across six device queues before its own terminal "Ok-AsyncData").
								//
								if(input instanceof AnnabelleReader) {
									try {
										String countCommand = "AsyncDataCount";
										output.write(countCommand,0,countCommand.length());
										output.flush();
										try {
											Thread.sleep(500);
										} catch (InterruptedException ie) {
											Thread.currentThread().interrupt();
										}
										String countLine = input.readLine();
										int expectedCount = -1;
										String marker = "AsyncDataCount#";
										if(countLine!=null && countLine.contains(marker)) {
											try {
												//
												// The count value is now followed by "|QueueStatus#..."
												// (added 2026-08-04, see conversation) -- take only up to
												// the next "|", not the whole remainder, or this throws
												// NumberFormatException on every call and silently falls
												// back to expectedCount=-1 (unbounded reads).
												//
												String afterMarker = countLine.substring(countLine.indexOf(marker)+marker.length());
												String countPart = afterMarker.contains("|") ? afterMarker.substring(0, afterMarker.indexOf("|")) : afterMarker;
												expectedCount = Integer.parseInt(countPart.trim());
											} catch (NumberFormatException nfe) {
												logger.warn("could not parse AsyncDataCount response: " + countLine);
											}
										}
										logger.debug("AsyncDataCount for " + aMicroController.getName() + " = " + expectedCount);
										((AnnabelleReader)input).setExpectedDataLineCount(expectedCount);

										//
										// Per-type available/dropped/flash-health-days breakdown,
										// added 2026-08-04 -- "DS=<available>,<dropped>,<flashHealthDays>
										// |Gloria=...|Seedling=...|Chinampa=...|Comma=...|Langley=...".
										// Built into a DeneChain here; "Items Downloaded" gets added to
										// each type's Dene later, from AsyncData's reply below, before
										// the whole thing is written to the denome once.
										//
										String queueStatusMarker = "QueueStatus#";
										if(countLine!=null && countLine.contains(queueStatusMarker)) {
											String queueStatus = countLine.substring(countLine.indexOf(queueStatusMarker)+queueStatusMarker.length());

											annabelleQueueStatusChain = new JSONObject();
											annabelleQueueStatusChain.put(TeleonomeConstants.DENE_DENE_NAME_ATTRIBUTE, "Annabelle Queue Status");
											JSONArray annabelleQueueStatusDenes = new JSONArray();
											annabelleQueueStatusChain.put("Denes", annabelleQueueStatusDenes);
											annabelleQueueStatusDeneByType = new HashMap<String, JSONObject>();

											for(String segment : queueStatus.split("\\|")) {
												int eq = segment.indexOf('=');
												if(eq<0) continue;
												String typeName = segment.substring(0, eq);
												String[] values = segment.substring(eq+1).split(",");
												if(values.length<3) continue;
												try {
													int available = Integer.parseInt(values[0].trim());
													long dropped = Long.parseLong(values[1].trim());
													long flashHealthDays = Long.parseLong(values[2].trim());

													JSONObject typeDene = new JSONObject();
													annabelleQueueStatusDenes.put(typeDene);
													typeDene.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, typeName);
													JSONArray typeDeneWords = new JSONArray();
													typeDene.put("DeneWords", typeDeneWords);
													typeDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Items Available", ""+available, null, TeleonomeConstants.DATATYPE_INTEGER, true));
													typeDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Items Dropped", ""+dropped, null, TeleonomeConstants.DATATYPE_LONG, true));
													typeDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Flash Health Days Remaining", ""+flashHealthDays, null, TeleonomeConstants.DATATYPE_LONG, true));
													annabelleQueueStatusDeneByType.put(typeName, typeDene);
												} catch (NumberFormatException nfe) {
													logger.warn("could not parse queue status segment '" + segment + "': " + Utils.getStringException(nfe));
												} catch (JSONException je) {
													logger.warn("could not build queue status Dene for segment '" + segment + "': " + Utils.getStringException(je));
												}
											}
										}
									} catch(IOException ce) {
										logger.warn("AsyncDataCount query failed for " + aMicroController.getName() + ": " + Utils.getStringException(ce));
									}
								}

								//
								// Annabelle (firmware 30+) sends at most the n of "AsyncData#<n>" records and keeps the
								// rest for the next AsyncData; n is what this Pi can deserialize in ~10 s (2026-12-19).
								// The reader stops deserializing when the pulse asks this thread to stop, and keeps
								// what it has not done for the next AsyncData. Older firmware ignores "#<n>".
								//
								String asyncCommand = asyncData;
								if(input instanceof AnnabelleReader) {
									asyncCommand = asyncData + "#" + AnnabelleReader.recommendedAsyncDataLines();
									((AnnabelleReader)input).setStopRequested(() -> !keepRunning);
								}
								logger.debug("requesting asyncdata: " + asyncCommand);
								output.write(asyncCommand,0,asyncCommand.length());
								output.flush();
								try {
									Thread.sleep(2000);
								} catch (InterruptedException e1) {
									e1.printStackTrace();
								}
								inputLine="";
								keepGoing=true;
								while(keepGoing) {
									if(input.ready()) {
										inputLine = input.readLine();
										logger.debug("receiving response :"+ inputLine);
										//
										// Reset diagnostics only mean something for a physical board, so
										// like AsyncDataCount above this is limited to AnnabelleReader
										// (serial ESP32 boards) -- software microcontrollers are untouched.
										//
										if(input instanceof AnnabelleReader) {
											recordMicrocontrollerResetInfo(aMicroController, inputLine);
										}
										//
										// Per-type downloaded-record counts, added 2026-08-04 --
										// "Ok-AsyncData#DS=<n>|Gloria=<n>|Seedling=<n>|Chinampa=<n>
										// |Comma=<n>|Langley=<n>". Added to each type's Dene (built
										// from AsyncDataCount above) as "Items Downloaded", then the
										// whole chain is written to the denome once, below.
										//
										String downloadedMarker = "Ok-AsyncData#";
										if(inputLine!=null && inputLine.contains(downloadedMarker)) {
											String downloaded = inputLine.substring(inputLine.indexOf(downloadedMarker)+downloadedMarker.length());
											for(String segment : downloaded.split("\\|")) {
												int eq = segment.indexOf('=');
												if(eq<0) continue;
												String typeName = segment.substring(0, eq);
												if(typeName.equals(RESET_INFO_KEY) || typeName.equals(CRASH_KEY)) continue;  // handled by recordMicrocontrollerResetInfo()
												if(typeName.equals("Remaining")) {
													// records Annabelle still has queued after this reply (firmware 30, 2026-12-19)
													String remaining = segment.substring(eq+1).trim();
													if(!remaining.equals("0")) logger.info("Annabelle still has " + remaining + " record(s) queued for " + aMicroController.getName());
													continue;
												}
												try {
													int downloadedCount = Integer.parseInt(segment.substring(eq+1).trim());
													if(downloadedCount>0) {
														logger.info("Annabelle downloaded for " + aMicroController.getName() + " " + typeName + ": " + downloadedCount);
													}
													if(annabelleQueueStatusDeneByType!=null && annabelleQueueStatusDeneByType.containsKey(typeName)) {
														JSONObject typeDene = annabelleQueueStatusDeneByType.get(typeName);
														JSONArray typeDeneWords = typeDene.getJSONArray("DeneWords");
														typeDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Items Downloaded", ""+downloadedCount, null, TeleonomeConstants.DATATYPE_INTEGER, true));
													}
												} catch (NumberFormatException nfe) {
													logger.warn("could not parse downloaded segment '" + segment + "': " + Utils.getStringException(nfe));
												} catch (JSONException je) {
													logger.warn("could not add Items Downloaded for segment '" + segment + "': " + Utils.getStringException(je));
												}
											}
										}

										//
										// Write the combined per-type queue status (available/dropped/
										// flash-health from AsyncDataCount + downloaded from AsyncData,
										// above) to the denome once per cycle, added 2026-08-04.
										// Telepathons, not Purpose/Internal -- this is Annabelle's own
										// device-reception health, the same category as every other
										// Telepathon DeneChain (Chinampa, Langley_West, etc.), and it
										// directly gates whether their data reaches the denome at all --
										// same spirit as Cerebellum's Telepathon Registry, which tracks
										// reception-layer device status separately from the parsed data.
										//
										if(annabelleQueueStatusChain!=null) {
											try {
												hypothalamus.aDenomeManager.removeDeneChain(TeleonomeConstants.NUCLEI_TELEPATHONS, "Annabelle Queue Status");
												hypothalamus.aDenomeManager.injectDeneChainIntoNucleus(TeleonomeConstants.NUCLEI_TELEPATHONS, annabelleQueueStatusChain);
											} catch (JSONException je) {
												logger.warn("could not write Annabelle Queue Status to the denome: " + Utils.getStringException(je));
											}
										}

										input.close();
										output.close();
										keepGoing=false;
									}else {
										try {
											if(!keepRunning) {
												break stop;
											}
											logger.debug("not ready sleeping 2000");
											Thread.sleep(2000);
										} catch (InterruptedException e) {
											e.printStackTrace();
										}
									}
								}

								if(!keepRunning) {
									break stop;
								}
								logger.info("received inputLine=" + inputLine);
								if(inputLine.startsWith("Ok") ||
										inputLine.startsWith(TeleonomeConstants.HEART_TOPIC_ASYNC_CYCLE_UPDATE) ||
										inputLine.startsWith("Command Not Found")
										) {
									keepGoing=false;
									logger.info("set keepGoing=false keepRunning="+ keepRunning);
								}else {
									counter++;
									if(counter>maxCounter) {
										keepGoing=false;
										logger.info("max retries reached, closing streams and reconnecting");
										if(input!=null)input.close();
										if(output!=null)output.close();
										reportMicrocontrollerCommunicationFailure(aMicroController, new IOException("No recognized response after " + maxCounter + " retries, last response: " + inputLine));
										try {
											aMicroController.reconnect();
										} catch (IOException re) {
											logger.warn("Reconnect failed for " + aMicroController.getName() + ": " + Utils.getStringException(re));
										}
									}else {
										keepGoing=true;
										logger.debug("AsyncCycle is processing " + aMicroController.getName()  + " retrying counter=" + counter);
									}
								}
								if(!keepRunning) {
									break stop;
								}
							}catch(IOException e) {
								logger.warn(Utils.getStringException(e));
								counter++;
								if(counter>maxCounter) {
									keepGoing=false;
									logger.info("max retries reached after IO error for " + aMicroController.getName() + ", giving up and reconnecting");
									reportMicrocontrollerCommunicationFailure(aMicroController, e);
									try {
										aMicroController.reconnect();
									} catch (IOException re) {
										logger.warn("Reconnect failed for " + aMicroController.getName() + ": " + Utils.getStringException(re));
									}
								} else {
									logger.info("After error wait 2 sec and try again");
									try {
										Thread.sleep(2000);
									} catch (InterruptedException e1) {
										e1.printStackTrace();
									}
								}
							}
						}while(keepGoing);

						if(!keepRunning) {
							break stop;
						}
						if(inputLine.startsWith(TeleonomeConstants.HEART_TOPIC_ASYNC_CYCLE_UPDATE)){
							logger.info("receive AsynC Update  from " + microControllerPointer + " inputLine="+ inputLine);
							ArrayList<Map.Entry<JSONObject, Integer>> sensorRequestQueuePositionDeneWordIndex = hypothalamus.aDenomeManager.getSensorsDeneWordsBySensorRequestQueuePositionByMicroControllerPointer( microControllerPointer);
							JSONObject currentlyProcessingSensorValueDeneJSONObject;

							String sensorValueString="";
							logger.debug("inputLine.substring(17)=" + inputLine.substring(17));
							String[] sensorDataTokens = inputLine.substring(17).split("#");
							String reportingAddress;
							JSONObject dataToPublishJSONObject = new JSONObject();
							if(sensorRequestQueuePositionDeneWordIndex!=null && sensorDataTokens!=null && sensorDataTokens.length>0) {
								for (Map.Entry<JSONObject, Integer> entry2 : sensorRequestQueuePositionDeneWordIndex) {
									currentlyProcessingSensorValueDeneJSONObject = entry2.getKey();
									logger.debug("currentlyProcessingSensorValueDeneJSONObject=" + currentlyProcessingSensorValueDeneJSONObject);

									adjustedIndex = ((Integer)entry2.getValue()).intValue()-1;
									logger.debug("processing sensor token:" + adjustedIndex);
									sensorValueString = sensorDataTokens[adjustedIndex];
									logger.debug("processing sensor token:" + adjustedIndex + " resulted in " + sensorValueString);
									if(sensorValueString!=null && !sensorValueString.equals("")){
										reportingAddress = (String) hypothalamus.aDenomeManager.extractDeneWordValueFromDene(currentlyProcessingSensorValueDeneJSONObject,"Reporting Address");
										try{
											Double parseValue = Double.parseDouble(sensorValueString.trim());
											dataToPublishJSONObject.put(reportingAddress, parseValue);
										}catch(NumberFormatException e){
											logger.debug(inputLine + " is not numeric");
										}
									}
								}
							}
							logger.debug("about to send async update to heart " + dataToPublishJSONObject.toString());
							hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_ASYNC_CYCLE_UPDATE, dataToPublishJSONObject.toString());

						}else if(inputLine.startsWith(TeleonomeConstants.HEART_TOPIC_TELEPATHON_STATUS)){
							String[] telepathontokens = inputLine.split("#");
							logger.info("publishing update to heart for telepathon AsynC Update  from " + microControllerPointer + " telepathonUpdate="+ telepathontokens[1]);
							hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_TELEPATHON_STATUS, telepathontokens[1]);
						}

						if(!aMicroController.isAsyncContinuous()) {
							asyncSingleDone.add(microControllerPointer);
						}

						if(asyncRequestDelayMillis>0) {
							if(!keepRunning) {
								break stop;
							}
							try {
								logger.debug("about to sleep " + asyncRequestDelayMillis);
								Thread.sleep(asyncRequestDelayMillis);
							} catch (InterruptedException e) {
								logger.warn(Utils.getStringException(e));
							}
						}
					}
					//
					// Nothing to poll (no microcontroller has async enabled, or every single-mode one
					// is already done): without this the loop spins at full CPU, logging every pass,
					// until the pulse sets keepRunning=false. Seen on Cleotilde 2026-10-18, whose
					// microcontrollers are all non-async: ~50 s of one core pinned every pulse and
					// all nine AsyncCycle log files rewritten within a second.
					//
					if(!polledAny) {
						try {
							Thread.sleep(1000);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							break stop;
						}
					}
				}
			}

		logger.debug("existing run method of mapbusthread");
//		try {
//			if(input!=null)input.close();
//			if(output!=null)output.close();
//		} catch (IOException e1) {
//			// TODO Auto-generated catch block
//			e1.printStackTrace();
//		}
		hypothalamus.aDenomeManager.storeLifeCycleEvent(TeleonomeConstants.LIFE_CYCLE_EVENT_END_ASYNCHRONOUS_CYCLE, System.currentTimeMillis(),TeleonomeConstants.LIFE_CYCLE_EVENT_ASYNCHRONOUS_VALUE);

	}

	public void executeCommand( String command, CommandRequest aCommandRequest, JSONObject dataPayloadJSONObject ){
		try {

			logger.debug("pulse is executing command1=" + command );

			if(command.equals(TeleonomeConstants.COMMAND_SHUTDOWN) || command.equals(TeleonomeConstants.COMMAND_SHUTDOWN_TEXT)){
				logger.debug("receive from command shuttind down");
				boolean shutdownOk = hypothalamus.motherMicroController.shuttingDownHypothalamus();
				logger.debug("receive from command shuttind down, shutdownOk=" + shutdownOk);
				if(shutdownOk) {
					JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandCompleted(aCommandRequest.getId());
					//
					// now check to see if the action that executes the shutdown command
					// that should have an identity of @Egg:Internal:Actuators:Shutdown:Active
					// should be set to false, so is not active on next startup
					Identity shutdownActionIdentity = new Identity(hypothalamus.aDenomeManager.getDenomeName(),TeleonomeConstants.NUCLEI_INTERNAL,TeleonomeConstants.DENECHAIN_ACTUATORS,TeleonomeConstants.SHUTDOWN_ACTION,TeleonomeConstants.DENEWORD_ACTIVE);
					try {
						hypothalamus.aDenomeManager.readAndModifyDeneWordByIdentity(shutdownActionIdentity, false);
					} catch (JSONException | InvalidDenomeException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					}

					hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
					//
					// wait a couple of seconds to make sure the heart does its job
					//
					try {
						Thread.sleep(2000);
					} catch (InterruptedException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					}

					Runtime.getRuntime().exec("sudo shutdown -h now");
				}else {
					JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandAsBadCommandCode(aCommandRequest.getId(),TeleonomeConstants.MOTHER_INVALIDATED_SHUTDOWN);
					hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
				}






			}else if(command.equals(TeleonomeConstants.COMMAND_REBOOT) || command.equals(TeleonomeConstants.COMMAND_REBOOT_TEXT)){
				logger.debug("receive from command reboot");
				boolean rebootOk = hypothalamus.motherMicroController.rebootingHypothalamus();
				if(rebootOk) {
					JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandCompleted(aCommandRequest.getId());
					hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
					//
					// wait a couple of seconds to make sure the heart does its job
					//
					logger.debug("in erbooting about to wait 2 sec");
					try {
						Thread.sleep(2000);
					} catch (InterruptedException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					}
					logger.debug("next line is sud reboot");
					
					Runtime.getRuntime().exec("sudo reboot");
				}else {
					JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandAsBadCommandCode(aCommandRequest.getId(),TeleonomeConstants.MOTHER_INVALIDATED_REBOOT);
					hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
				}



			}else if(command.equals(TeleonomeConstants.COMMAND_KILL_PULSE)){

				logger.debug("receive command to kill pulse ");
				//
				// stopped for maintenance (2026-11-19): the code was good (we are here), so if the page sent a token, say
				// so in a file the Medula and the web page read: the Medula then leaves the Hypothalamus stopped
				if(dataPayloadJSONObject!=null && dataPayloadJSONObject.optString(TeleonomeConstants.MAINTENANCE_TOKEN, "").length()>=16) {
					try {
						int minutes = dataPayloadJSONObject.optInt(TeleonomeConstants.MAINTENANCE_MINUTES, TeleonomeConstants.MAINTENANCE_DEFAULT_MINUTES);
						minutes = Math.max(5, Math.min(TeleonomeConstants.MAINTENANCE_MAX_MINUTES, minutes));
						long now = System.currentTimeMillis(), until = now + minutes*60000L;
						JSONObject stop = new JSONObject();
						stop.put("Token", dataPayloadJSONObject.getString(TeleonomeConstants.MAINTENANCE_TOKEN));
						stop.put("Stopped At", now);
						stop.put("Until", until);
						stop.put("Until Text", new java.util.Date(until).toString());
						stop.put("Client Ip", aCommandRequest.getClientIp());
						stop.put("By", "Stop Hypothalamus");
						org.apache.commons.io.FileUtils.writeStringToFile(new File(Utils.getLocalDirectory() + TeleonomeConstants.HYPOTHALAMUS_STOPPED_FILE), stop.toString(), "UTF-8");
						logger.warn("stopped for maintenance until " + stop.getString("Until Text"));
					} catch (IOException | JSONException e) {
						logger.warn(Utils.getStringException(e));
					}
				}
				hypothalamus.aDenomeManager.markCommandCompleted(aCommandRequest.getId());
				System.exit(0);

			}else if(command.equals(TeleonomeConstants.COMMAND_STOP_ORGAN)){
				//
				// Stop Heart / Cerebellum / Hippocampus (Diagnostics page, 2026-11-22): the code was good (we are here).
				// Write <Organ>Stopped.info first, so the Medula leaves the organ alone, then kill it: politely, and
				// after 10 s for good. The kill runs in its own thread so the commands behind this one are not held up.
				String organ = dataPayloadJSONObject==null ? "" : dataPayloadJSONObject.optString(TeleonomeConstants.STOP_ORGAN_NAME, "");
				if(!com.teleonome.framework.utils.OrganStop.isOrgan(organ)) {
					logger.warn("StopOrgan for an unknown organ: " + organ);
					JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandAsBadCommandCode(aCommandRequest.getId(), "Unknown organ " + organ);
					hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
					return;
				}
				try {
					int minutes = dataPayloadJSONObject.optInt(TeleonomeConstants.MAINTENANCE_MINUTES, TeleonomeConstants.MAINTENANCE_DEFAULT_MINUTES);
					minutes = Math.max(5, Math.min(TeleonomeConstants.MAINTENANCE_MAX_MINUTES, minutes));
					JSONObject stop = com.teleonome.framework.utils.OrganStop.writeStop(Utils.getLocalDirectory(), organ, minutes, aCommandRequest.getClientIp());
					logger.warn(organ + " stopped by a person until " + stop.getString("Until Text"));
				} catch (IOException | JSONException e) {
					// without the file the Medula would start it again within minutes: do not kill it
					logger.warn("could not write the stop file of " + organ + ", not stopping it: " + Utils.getStringException(e));
					JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandAsBadCommandCode(aCommandRequest.getId(), "Could not write " + com.teleonome.framework.utils.OrganStop.stopFileName(organ));
					hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
					return;
				}
				JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandCompleted(aCommandRequest.getId());
				// before the kill: once the Heart is gone this cannot be published
				hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
				// '[H]eart.jar': the bracket keeps pkill from matching sudo's command line, the quotes keep sh from
				// globbing it into the jar file of this directory
				final String pattern = "'[" + organ.charAt(0) + "]" + organ.substring(1) + ".jar'";
				final String organName = organ;
				new Thread(() -> {
					try {
						Utils.executeCommand("sudo pkill -f " + pattern);
						for(int i=0;i<10 && com.teleonome.framework.utils.OrganStop.isRunning(organName);i++) Thread.sleep(1000);
						if(com.teleonome.framework.utils.OrganStop.isRunning(organName)) {
							logger.warn(organName + " still running 10 s after SIGTERM, killing it");
							Utils.executeCommand("sudo pkill -9 -f " + pattern);
						}
						logger.warn(organName + " stopped, running=" + com.teleonome.framework.utils.OrganStop.isRunning(organName));
					} catch (Exception e) {
						logger.warn(Utils.getStringException(e));
					}
				}, "StopOrgan-" + organ).start();
				return;
			}

			logger.debug("line 712 command=" + command);
			if(!command.equals(TeleonomeConstants.COMMAND_QUEUE_EMPTY) ){
				//
				// if there is a payload, apply it to the mutation
				// re save the denome
				// so that when it is executed below, the mutation to be executed 
				// will have the updated data
				JSONObject  mutationJSONObject=null;
				logger.debug("line 720 dataPayloadJSONObject=" + dataPayloadJSONObject);

				if(dataPayloadJSONObject!=null){
					try {
						mutationJSONObject = hypothalamus.aDenomeManager.injectPayloadIntoStateMutation(dataPayloadJSONObject);
						logger.debug("line 725 mutationJSONObject=" + mutationJSONObject);

					} catch (InvalidMutation e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
						//
						// a structural payload that breaks a rule (2026-11-08, see StructuralPayload): nothing was
						// changed; say why on the command, like a wrong code, so the web page can tell the person
						String message = e.getMessage();
						if(message!=null && message.startsWith("Structural payload refused")) {
							String reason = "Refused: " + message.substring("Structural payload refused: ".length() < message.length() ? "Structural payload refused: ".length() : 0);
							if(reason.length()>480) reason = reason.substring(0, 480);
							JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandAsBadCommandCode(aCommandRequest.getId(), reason);
							hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
							return;
						}
					}catch (IOException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					}

				}

				//
				// flag that we are starting a mutation
				//hypothalamus.mutationIsInEffect=true;



				//
				// execute the command
				//

				JSONArray actuatorLogicProcessingDeneJSONArray = new JSONArray();
				//JSONObject mutationAttributeJSONObject=null;
				try {
					//mutationJSONObject = aDenomeManager.readImmediateMutation(mutationFileName);
					logger.info("about to read " + command);

					if(command.equals(TeleonomeConstants.COMMAND_REBOOT_ENABLE_HOST) || 
							command.equals(TeleonomeConstants.COMMAND_SHUTDOWN_ENABLE_HOST)
							){
						if(dataPayloadJSONObject==null)mutationJSONObject = hypothalamus.aDenomeManager.readImmediateMutation("SetHostMode");

					}else if(command.equals(TeleonomeConstants.COMMAND_REBOOT_ENABLE_NETWORK) || 
							command.equals(TeleonomeConstants.COMMAND_SHUTDOWN_ENABLE_NETWORK)
							){
						if(dataPayloadJSONObject==null) {
							mutationJSONObject = hypothalamus.aDenomeManager.readImmediateMutation("SetNetworkMode");
						}

					}else{
						logger.info("about to read  mutation for " + command);
						if(dataPayloadJSONObject==null)mutationJSONObject = hypothalamus.aDenomeManager.readImmediateMutation(command);
					}



					logger.info("mutationJSONObject " + mutationJSONObject);
					if(mutationJSONObject!=null){
						hypothalamus.executeMutation(mutationJSONObject);
					}
				} catch (InvalidMutation e) {
					// TODO Auto-generated catch block
					logger.warn(Utils.getStringException(e));
				} catch (InvalidDenomeException e1) {
					// TODO Auto-generated catch block
					logger.debug(Utils.getStringException(e1));
				} catch (JSONException e) {
					// TODO Auto-generated catch block
					logger.warn(Utils.getStringException(e));
				}

				//
				// which means that whatever Denome editing has already ocurred
				// therefore save it to disk so that the webserver can read it
				//
				hypothalamus.aDenomeManager.writeDenomeToDisk(true);
				//
				// now store the mutation in the database
				// as a MutationEvent
				//
				if(mutationJSONObject!=null){
					try {
						JSONObject mutationEventJSONObject = hypothalamus.aDenomeManager.createMutationEventFromMutation( mutationJSONObject, actuatorLogicProcessingDeneJSONArray);
						hypothalamus.aDenomeManager.storeMutationEvent(mutationEventJSONObject);
					} catch (PersistenceException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					}
				}
				//
				// and update the database
				logger.debug("about to mark commandrequest as cmpleted, " + aCommandRequest.getId());
				JSONObject commandResponseJSONObject = hypothalamus.aDenomeManager.markCommandCompleted(aCommandRequest.getId());
				hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_UPDATE_FORM_RESPONSE, commandResponseJSONObject.toString());
				//
				// finally, if the comand was to reboot or shutdown
				// changing mode, execute the reboot or shutdown
				//
				logger.debug("line 658, command=" + command);
				if(command.equals(TeleonomeConstants.COMMAND_SHUTDOWN_ENABLE_HOST)){
					String logFileName="/home/pi/Teleonome/hostmode.log";

					Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/hostmode.sh ");

					File file = new File(logFileName);
					while(!file.isFile()){

					}
					try {
						Thread.sleep(2000);
					} catch (InterruptedException e) {
						// TODO Auto-generated catch block
						e.printStackTrace();
					}
					Runtime.getRuntime().exec("sudo shutdown -h now");
				}else if(command.equals(TeleonomeConstants.COMMAND_SHUTDOWN_ENABLE_NETWORK)){

					try {



						String teleonomeName = hypothalamus.aDenomeManager.getDenomeName();
						MutationIdentity identity = new MutationIdentity(teleonomeName,"SetNetworkMode", "On Load", "Update SSID", "Update SSID");
						String ssid = (String) DenomeUtils.getDeneWordAttributeFromMutationByMutationIdentity(mutationJSONObject, identity, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
						identity = new MutationIdentity(teleonomeName,"SetNetworkMode", "On Load", "Update PSK", "Update PSK");
						String password = (String) DenomeUtils.getDeneWordAttributeFromMutationByMutationIdentity(mutationJSONObject, identity, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
						NetworkUtilities.createNetworkSupplicant(ssid, password);
						//
						// now that the supplicant has been created, update the
						// command so that the password is not visible
						JSONObject payload = new JSONObject(aCommandRequest.getDataPayload());

						JSONObject payloadJSONObject = payload.getJSONObject("Payload");
						JSONArray updatesJSONArray = payloadJSONObject.getJSONArray("Updates");
						logger.debug("line 698 of inject, payloadJSONObject=" + payloadJSONObject);

						JSONObject updateJSNObject;
						String updateTargetPointer;
						for(int j=0;j<updatesJSONArray.length();j++){
							updateJSNObject = updatesJSONArray.getJSONObject(j);
							//
							// each update object has two parameters, the target and the value
							//
							updateTargetPointer = updateJSNObject.getString(TeleonomeConstants.MUTATION_PAYLOAD_UPDATE_TARGET);
							//updateJSNObject.get("Value");
							if(updateTargetPointer.equals("@On Load:Update PSK:Update PSK")) {
								updateJSNObject.put("Value", "*");
							}
						}
						hypothalamus.aDenomeManager. offuscateWifiPasswordInCommand(aCommandRequest.getId(), payload.toString());

						String logFileName="/home/pi/Teleonome/networkmode.log";
						//
						// what to run will depend on wheter there is one or two cards
						// if there is only one card then run
						int numberOfAvailableWifiAdapters = NetworkUtilities.getNumberOfAvailableWifiAdapters();
						if(numberOfAvailableWifiAdapters==2) {
							Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/network_with_internal_mode.sh " );
							logFileName="/home/pi/Teleonome/networkwithinternal.log";
						}else {
							Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/networkmode.sh " );
							logFileName="/home/pi/Teleonome/networkmode.log";
						}
						File file = new File(logFileName);
						while(!file.isFile()){

						}
						try {
							Thread.sleep(2000);
						} catch (InterruptedException e) {
							// TODO Auto-generated catch block
							e.printStackTrace();
						}
						Runtime.getRuntime().exec("sudo shutdown -h now");
					} catch (IOException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));

					}catch (InvalidMutation | InvalidDenomeException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					}


				}else if(command.equals(TeleonomeConstants.COMMAND_REBOOT_ENABLE_NETWORK)){
					try {

						String teleonomeName = hypothalamus.aDenomeManager.getDenomeName();
						MutationIdentity identity = new MutationIdentity(teleonomeName,"SetNetworkMode", "On Load", "Update SSID", "Update SSID");
						String ssid = (String) DenomeUtils.getDeneWordAttributeFromMutationByMutationIdentity(mutationJSONObject, identity, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
						identity = new MutationIdentity(teleonomeName,"SetNetworkMode", "On Load", "Update PSK", "Update PSK");
						String password = (String) DenomeUtils.getDeneWordAttributeFromMutationByMutationIdentity(mutationJSONObject, identity, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
						logger.debug("about to create supplicant with ssid=" + ssid + " password=" + password);
						NetworkUtilities.createNetworkSupplicant(ssid, password);
						String logFileName="/home/pi/Teleonome/networkmode.log";

						//
						// now that the supplicant has been created, update the
						// command so that the password is not visible
						JSONObject payload = new JSONObject(aCommandRequest.getDataPayload());

						JSONObject payloadJSONObject = payload.getJSONObject("Payload");
						JSONArray updatesJSONArray = payloadJSONObject.getJSONArray("Updates");
						logger.debug("line 758 of inject, payloadJSONObject=" + payloadJSONObject);

						JSONObject updateJSNObject;
						String updateTargetPointer;
						for(int j=0;j<updatesJSONArray.length();j++){
							updateJSNObject = updatesJSONArray.getJSONObject(j);
							//
							// each update object has two parameters, the target and the value
							//
							updateTargetPointer = updateJSNObject.getString(TeleonomeConstants.MUTATION_PAYLOAD_UPDATE_TARGET);
							//updateJSNObject.get("Value");
							if(updateTargetPointer.equals("@On Load:Update PSK:Update PSK")) {
								updateJSNObject.put("Value", "*");
							}
						}
						hypothalamus.aDenomeManager. offuscateWifiPasswordInCommand(aCommandRequest.getId(), payload.toString());

						//
						// what to run will depend on wheter there is one or two cards
						// if there is only one card then run
						int numberOfAvailableWifiAdapters = NetworkUtilities.getNumberOfAvailableWifiAdapters();
						if(numberOfAvailableWifiAdapters==2) {
							Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/network_with_internal_mode.sh " );
							logFileName="/home/pi/Teleonome/networkwithinternal.log";
						}else {
							Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/networkmode.sh " );
							logFileName="/home/pi/Teleonome/networkmode.log";
						}



						File file = new File(logFileName);
						while(!file.isFile()){

						}
						try {
							Thread.sleep(2000);
						} catch (InterruptedException e) {
							// TODO Auto-generated catch block
							e.printStackTrace();
						}
						Runtime.getRuntime().exec("sudo reboot");
					} catch (IOException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));

					}catch (InvalidMutation | InvalidDenomeException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					}
				}else if(command.equals(TeleonomeConstants.COMMAND_REBOOT_ENABLE_HOST)){
					logger.debug("about to reboot ena=ble host");
					String logFileName="/home/pi/Teleonome/hostmode.log";

					Runtime.getRuntime().exec("sudo sh /home/pi/Teleonome/hostmode.sh " );
					try {
						Thread.sleep(1000);
					} catch (InterruptedException e) {
						// TODO Auto-generated catch block
						e.printStackTrace();
					}
					File file = new File(logFileName);
					while(!file.isFile()){

					}

					Runtime.getRuntime().exec("sudo reboot");
				}
			}

		} catch (ConnectException e) {
			// TODO Auto-generated catch block
			logger.debug("The Command Server is not responding");
			hypothalamus.mutationIsInEffect=false;
			try {
				//logger.debug("about to sleep, running=" + running);
				Thread.sleep(10000);
			} catch (InterruptedException qe) {
				// TODO Auto-generated catch block
				logger.debug("Interrupted Sleep of the CommandServer Thread,"  );
				//logger.warn(Utils.getStringException(e));
			}

		} catch (IOException e) {
			// TODO Auto-generated catch block
			logger.debug("Sleep interrupted");
		}
	}

	private void processRememberedWords() throws InvalidDenomeException {
		//
		// now check to see if any chains or words need to be unwrapped
		// first do the chains
		//
		DenomeManager aDenomeManager = hypothalamus.aDenomeManager;
		JSONObject currentPulse = aDenomeManager.getCurrentlyCreatingPulseJSONObject();
		currentPulse.getString(TeleonomeConstants.PULSE_TIMESTAMP);
		long lastPulseTime = currentPulse.getLong(TeleonomeConstants.PULSE_TIMESTAMP_MILLISECONDS);
		MnemosyneManager aMnemosyneManager = hypothalamus.aMnemosyneManager;
		Hashtable<String,ArrayList> deneChainsToRememberByTeleonome = aDenomeManager.getDeneChainsToRememberByTeleonome();
		String rememberedeneChainPointer;

		String valueType, units;
		aDenomeManager.getTeleonomeTimeZone();
		String teleonomeName = aDenomeManager.getDenomeName();
		ArrayList teleonomeRememberedDeneChainsArrayList = deneChainsToRememberByTeleonome.get(teleonomeName);
		logger.debug("for " + teleonomeName + " teleonomeRememberedDeneChainsArrayList: " + teleonomeRememberedDeneChainsArrayList );
		Object value;
		if(teleonomeRememberedDeneChainsArrayList!=null && teleonomeRememberedDeneChainsArrayList.size()>0) {
			Identity deneChainIdentity;
			for( int i=0;i<teleonomeRememberedDeneChainsArrayList.size();i++) {

				rememberedeneChainPointer = (String) teleonomeRememberedDeneChainsArrayList.get(i);	
				deneChainIdentity = new Identity(rememberedeneChainPointer);
				JSONObject deneChainJSONObject = aDenomeManager.getDeneChainByIdentity(deneChainIdentity);
				new Hashtable();
				JSONArray denes = deneChainJSONObject.getJSONArray("Denes");
				JSONObject dene, deneWord;
				JSONArray deneWords;
				Identity includedRememberedIdentity;
				for(int l=0;l<denes.length();l++) {
					dene = (JSONObject)denes.get(l);
					deneWords = dene.getJSONArray("DeneWords");
					for(int j=0;j<deneWords.length();j++) {
						deneWord = (JSONObject)deneWords.get(j);
						includedRememberedIdentity = new Identity(deneChainIdentity.getTeleonomeName(), deneChainIdentity.getNucleusName(), deneChainIdentity.getDenechainName(), dene.getString(TeleonomeConstants.DENE_DENE_NAME_ATTRIBUTE),deneWord.getString(TeleonomeConstants.DENEWORD_NAME_ATTRIBUTE));
						value = getDeneWordByIdentity(currentPulse,includedRememberedIdentity, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
						valueType = (String) getDeneWordByIdentity(currentPulse, includedRememberedIdentity, TeleonomeConstants.DENEWORD_VALUETYPE_ATTRIBUTE);
						units = (String) getDeneWordByIdentity(currentPulse, includedRememberedIdentity, TeleonomeConstants.DENEWORD_UNIT_ATTRIBUTE);
						logger.debug("about to unwrap " + includedRememberedIdentity.toString() + " with value:" + value  + " and valueType=" + valueType + " units=" + units);
						aMnemosyneManager.unwrap( teleonomeName, lastPulseTime, includedRememberedIdentity.toString(), valueType,value, TeleonomeConstants.REMEMBERED_DENEWORD_SOURCE_PULSE, units);			
					}
				}
			}
		}
		//
		// now do the denes
		//

		Hashtable<String,ArrayList> denesToRememberByTeleonome = aDenomeManager.getDenesToRememberByTeleonome();
		String rememberedenePointer;

		ArrayList teleonomeRememberedDenesArrayList = denesToRememberByTeleonome.get(teleonomeName);
		logger.debug("for " + teleonomeName + " teleonomeRememberedDenesArrayList: " + teleonomeRememberedDenesArrayList );

		if(teleonomeRememberedDenesArrayList!=null && teleonomeRememberedDenesArrayList.size()>0) {
			Identity deneIdentity;
			for( int i=0;i<teleonomeRememberedDenesArrayList.size();i++) {

				rememberedenePointer = (String) teleonomeRememberedDenesArrayList.get(i);	
				deneIdentity = new Identity(rememberedenePointer);
				JSONObject deneJSONObject = aDenomeManager.getDeneByIdentity(deneIdentity);
				new Hashtable();
				JSONArray deneWords = deneJSONObject.getJSONArray("DeneWords");
				JSONObject deneWord;
				Identity includedRememberedIdentity;
				for(int j=0;j<deneWords.length();j++) {
					deneWord = (JSONObject)deneWords.get(j);
					includedRememberedIdentity = new Identity(deneIdentity.getTeleonomeName(), deneIdentity.getNucleusName(), deneIdentity.getDenechainName(), deneJSONObject.getString(TeleonomeConstants.DENE_DENE_NAME_ATTRIBUTE),deneWord.getString(TeleonomeConstants.DENEWORD_NAME_ATTRIBUTE));
					value = getDeneWordByIdentity(currentPulse,includedRememberedIdentity, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
					valueType = (String) getDeneWordByIdentity(currentPulse, includedRememberedIdentity, TeleonomeConstants.DENEWORD_VALUETYPE_ATTRIBUTE);
					units = (String) getDeneWordByIdentity(currentPulse, includedRememberedIdentity, TeleonomeConstants.DENEWORD_VALUETYPE_ATTRIBUTE);
					logger.debug("about to unwrap " + includedRememberedIdentity.toString() + " with value:" + value  + " and valueType=" + valueType);
					aMnemosyneManager.unwrap( teleonomeName, lastPulseTime, includedRememberedIdentity.toString(), valueType,value, TeleonomeConstants.REMEMBERED_DENEWORD_SOURCE_PULSE,units);			
				}

			}
		}

		//
		// now do the denewords
		//

		String rememberedWordPointer;

		Hashtable<String,ArrayList> deneWordsToRememberByTeleonome = aDenomeManager.getDeneWordsToRememberByTeleonome();
		logger.debug("deneWordsToRememberByTeleonome " + deneWordsToRememberByTeleonome );

		ArrayList teleonomeRememberedWordsArrayList = deneWordsToRememberByTeleonome.get(teleonomeName);
		logger.debug("for " + teleonomeName + " teleonomeRememberedWordsArrayList: " + teleonomeRememberedWordsArrayList );

		if(teleonomeRememberedWordsArrayList!=null && teleonomeRememberedWordsArrayList.size()>0) {

			for( int i=0;i<teleonomeRememberedWordsArrayList.size();i++) {
				rememberedWordPointer = (String) teleonomeRememberedWordsArrayList.get(i);
				value = getDeneWordByIdentity(currentPulse,new Identity(rememberedWordPointer), TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
				valueType = (String) getDeneWordByIdentity(currentPulse, new Identity(rememberedWordPointer), TeleonomeConstants.DENEWORD_VALUETYPE_ATTRIBUTE);
				units = (String) getDeneWordByIdentity(currentPulse, new Identity(rememberedWordPointer), TeleonomeConstants.DENEWORD_UNIT_ATTRIBUTE);

				logger.debug("about to unwrap " + rememberedWordPointer + " with value:" + value  + " and valueType=" + valueType);
				if(value!=null && valueType!=null) {
					aMnemosyneManager.unwrap( teleonomeName, lastPulseTime, rememberedWordPointer, valueType,value, TeleonomeConstants.REMEMBERED_DENEWORD_SOURCE_PULSE, units);
				}else {
					logger.warn("Unwrap of " + rememberedWordPointer + " FAILED because value:" + value  + " and valueType=" + valueType);

				}
			}
		}
	}


	public  Object getDeneWordByIdentity(JSONObject dataSource, Identity identity, String whatToBring) throws InvalidDenomeException{
		JSONArray deneChainsArray=null;
		Object toReturn=null;
		try {

			String nucleusName=identity.getNucleusName();
			String deneChainName=identity.getDenechainName();
			String deneName=identity.getDeneName();
			String deneWordName=identity.getDeneWordName();

			//	//System.out.println("poijbt 1");
			//
			// now parse them
			JSONObject denomeObject = dataSource.getJSONObject("Denome");
			JSONArray nucleiArray = denomeObject.getJSONArray("Nuclei");
			String name;
			JSONObject aJSONObject, internalNucleus = null,purposeNucleus = null,mnemosyneNucleus=null, humanInterfaceNucleus=null;
			//	//System.out.println("poijbt 2");
			for(int i=0;i<nucleiArray.length();i++){
				aJSONObject = (JSONObject) nucleiArray.get(i);
				name = aJSONObject.getString("Name");
				if(name.equals(TeleonomeConstants.NUCLEI_INTERNAL)){
					internalNucleus= aJSONObject;
					deneChainsArray = internalNucleus.getJSONArray("DeneChains");
				}else if(name.equals(TeleonomeConstants.NUCLEI_PURPOSE)){
					purposeNucleus= aJSONObject;
					deneChainsArray = purposeNucleus.getJSONArray("DeneChains");
				}else if(name.equals(TeleonomeConstants.NUCLEI_MNEMOSYNE)){
					mnemosyneNucleus= aJSONObject;
				}else if(name.equals(TeleonomeConstants.NUCLEI_HUMAN_INTERFACE)){
					humanInterfaceNucleus= aJSONObject;
				}

			}
			//	//System.out.println("poijbt 3");
			if(nucleusName.equals(TeleonomeConstants.NUCLEI_INTERNAL)){
				deneChainsArray = internalNucleus.getJSONArray("DeneChains");
			}else if(nucleusName.equals(TeleonomeConstants.NUCLEI_PURPOSE)){
				deneChainsArray = purposeNucleus.getJSONArray("DeneChains");
			}else if(nucleusName.equals(TeleonomeConstants.NUCLEI_MNEMOSYNE)){
				deneChainsArray = mnemosyneNucleus.getJSONArray("DeneChains");
			}else if(nucleusName.equals(TeleonomeConstants.NUCLEI_HUMAN_INTERFACE)){
				deneChainsArray = humanInterfaceNucleus.getJSONArray("DeneChains");
			}
			//	//System.out.println("poijbt 4");
			JSONObject aDeneJSONObject, aDeneWordJSONObject;
			JSONArray denesJSONArray, deneWordsJSONArray;
			for(int i=0;i<deneChainsArray.length();i++){
				aJSONObject = (JSONObject) deneChainsArray.get(i);
				if(aJSONObject.getString("Name").equals(deneChainName)){
					denesJSONArray = aJSONObject.getJSONArray("Denes");
					for(int j=0;j<denesJSONArray.length();j++){
						aDeneJSONObject = (JSONObject) denesJSONArray.get(j);
						//	//System.out.println("poijbt 5");
						if(aDeneJSONObject.getString("Name").equals(deneName)){
							deneWordsJSONArray = aDeneJSONObject.getJSONArray("DeneWords");
							for(int k=0;k<deneWordsJSONArray.length();k++){

								aDeneWordJSONObject = (JSONObject) deneWordsJSONArray.get(k);
								//subscriberThreadLogger.debug("aDeneWordJSONObject=" + aDeneWordJSONObject.getString("Name") + " deneWordName=" + deneWordName);
								if(aDeneWordJSONObject.getString("Name").equals(deneWordName)){
									//	//System.out.println("poijbt 7");
									if(whatToBring.equals(TeleonomeConstants.COMPLETE)){
										toReturn= aDeneWordJSONObject;
									}else{
										toReturn= aDeneWordJSONObject.get(whatToBring);
									}
								}
							}
						}
					}

				}
			}
		} catch (JSONException e) {
			// TODO Auto-generated catch block
			// TODO Auto-generated catch block
			Hashtable info = new Hashtable();

			String m = "The denome is not formated Correctly. Error:" + e.getMessage() +" Stacktrace:" + ExceptionUtils.getStackTrace(e);
			info.put("message", m);
			throw new InvalidDenomeException(info);
		}
		dataSource=null;
		return toReturn;
	}

	private void processEvent(JSONObject eventJSONObject ,String inputLine) throws InvalidDenomeException {			
		JSONObject currentlyProcessingEventValueDefinitionDeneJSONObject;
		int positionNumberSamplesToken, currentlyProcessingEventValueDefinitionPosition;
		JSONObject  newValueDeneWord;
		String eventMnemosyneDestinationPointer;
		JSONObject eventMnemosyneDestinationDeneChain, newEventDeneJSONObject;
		JSONArray eventMnemosyneDestinationDeneChainDenes, newEventDeneWordsJSONArray;

		String eventDataStructureValueListPointer, eventValueString;
		ArrayList<Map.Entry<JSONObject,Integer>> eventValueDefinitions;
		String[] eventDataTokens;
		int adjustedIndex;

		int newDenePosition;
		DateTimeFormatter timeStampformatter = DateTimeFormatter.ofPattern(TeleonomeConstants.MNEMOSYNE_TIMESTAMP_FORMAT);
		LocalDateTime currentTime = LocalDateTime.now();
		currentTime.format(timeStampformatter);
		DateTimeFormatter timeformatter = DateTimeFormatter.ofPattern(TeleonomeConstants.MNEMOSYNE_TIME_FORMAT);
		String formatedCurrentTime = currentTime.format(timeformatter);
		long currentTimeMillis = System.currentTimeMillis();
		String eventValueUnits, eventValueValueType, eventValueDeneWordName;
		String eventValueSeriesType;

		String eventName = eventJSONObject.getString(TeleonomeConstants.DENEWORD_NAME_ATTRIBUTE);
		eventMnemosyneDestinationPointer = (String) hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordTypeFromDene(eventJSONObject, TeleonomeConstants.DENEWORD_TYPE_EVENT_MNEMOSYNE_DESTINATION, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
		eventMnemosyneDestinationDeneChain = hypothalamus.aDenomeManager.getDeneChainByIdentity(new Identity(eventMnemosyneDestinationPointer));
		eventMnemosyneDestinationDeneChainDenes = eventMnemosyneDestinationDeneChain.getJSONArray("Denes");
		eventDataStructureValueListPointer = (String) hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordTypeFromDene(eventJSONObject, TeleonomeConstants.DENEWORD_TYPE_EVENT_DATA_STRUCTURE_VALUE_LIST, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
		eventValueDefinitions =  hypothalamus.aDenomeManager.getEventStringQueuePositionDeneWordIndexByEventDataStructureValueListPointer( eventDataStructureValueListPointer);
		positionNumberSamplesToken =	hypothalamus.aDenomeManager.getPositionNumberOfSamplesByEventDataStructureValueListPointer( eventDataStructureValueListPointer);

		String eventMnemosyneOperationIndexPointer = "";

		eventDataTokens = inputLine.split("#");
		//
		// the json object that represents the new dene in the des
		newEventDeneJSONObject = new JSONObject();
		newEventDeneWordsJSONArray = new JSONArray();
		newEventDeneJSONObject.put("DeneWords", newEventDeneWordsJSONArray);
		eventMnemosyneDestinationDeneChainDenes.put(newEventDeneJSONObject);

		newEventDeneJSONObject.put("Name", eventName);
		newEventDeneJSONObject.put("Timestamp", formatedCurrentTime);
		newEventDeneJSONObject.put("Timestamp Milliseconds", currentTimeMillis);
		newDenePosition = hypothalamus.aDenomeManager.getNextPostionForDeneInMnemosyneChain(eventMnemosyneDestinationDeneChain, eventName);
		newEventDeneJSONObject.put("Position", newDenePosition);


		for (Map.Entry<JSONObject, Integer> entry2 : eventValueDefinitions) {
			currentlyProcessingEventValueDefinitionDeneJSONObject = entry2.getKey();
			currentlyProcessingEventValueDefinitionPosition = entry2.getValue();
			logger.debug("currentlyProcessingEventValueDefinitionPosition=" + currentlyProcessingEventValueDefinitionPosition);
			eventValueDeneWordName = (String) hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(currentlyProcessingEventValueDefinitionDeneJSONObject, "DeneWord Name", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
			eventValueValueType = (String) hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(currentlyProcessingEventValueDefinitionDeneJSONObject, "Value Type", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
			eventValueUnits = (String) hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(currentlyProcessingEventValueDefinitionDeneJSONObject, "Unit", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
			eventValueSeriesType = (String) hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(currentlyProcessingEventValueDefinitionDeneJSONObject, "Series Type", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
			Object eventValueRangeMinimumValue = hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(currentlyProcessingEventValueDefinitionDeneJSONObject, "Range Minimum", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
			Object eventValueRangeMaximumValue = hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordNameFromDene(currentlyProcessingEventValueDefinitionDeneJSONObject, "Range Maximum", TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);

			if(currentlyProcessingEventValueDefinitionPosition>positionNumberSamplesToken) {
				//
				// if we are here, it means that we have finished all the data
				// except the samples.  this is the last iteration of the for loop  
				// right above, so make a new loop to loop over the samples
				// starting with token positionNumberSamplesToken+1
				// alternating between timestamp and value
				// to create a time series element


				String sampleValue;
				JSONObject eventDataPointJSONObject;
				JSONArray arrayTimeSeries = new JSONArray();
				for(int n=positionNumberSamplesToken+1;n<eventDataTokens.length;n+=2){
					long timestamp = 1000*Long.parseLong(eventDataTokens[n]);
					sampleValue = eventDataTokens[n+1];
					eventDataPointJSONObject = new JSONObject();
					eventDataPointJSONObject.put("Pulse Timestamp in Milliseconds", timestamp);
					arrayTimeSeries.put(eventDataPointJSONObject);
					if(eventValueValueType.equals(TeleonomeConstants.DATATYPE_INTEGER)) {
						int value = Integer.parseInt(sampleValue);
						eventDataPointJSONObject.put("Value",value);
					}else if(eventValueValueType.equals(TeleonomeConstants.DATATYPE_DOUBLE)) {
						double value = Double.parseDouble(sampleValue);
						eventDataPointJSONObject.put("Value",value);
					}else if(eventValueValueType.equals(TeleonomeConstants.DATATYPE_LONG)) {
						long value = Long.parseLong(sampleValue);
						eventDataPointJSONObject.put("Value",value);
					}

				}

				newValueDeneWord = Utils.createDeneWordJSONObject(eventValueDeneWordName, arrayTimeSeries, eventValueUnits, eventValueValueType, true);
				newValueDeneWord.put("Series Type", eventValueSeriesType);
				if(eventValueRangeMinimumValue!=null) {
					newValueDeneWord.put("Minimum", Integer.parseInt((String) eventValueRangeMinimumValue));
				}
				if(eventValueRangeMaximumValue!=null) {
					newValueDeneWord.put("Maximum", Integer.parseInt((String) eventValueRangeMaximumValue));
				}
				newEventDeneWordsJSONArray.put(newValueDeneWord);

			}else {
				adjustedIndex = ((Integer)entry2.getValue()).intValue()-1;
				logger.debug("processing event token:" + adjustedIndex );   
				eventValueString = eventDataTokens[adjustedIndex];
				logger.debug("processing event token:" + adjustedIndex + " resutled in " + eventValueString);   

				if(eventValueString!=null && !eventValueString.equals("")){
					if(eventValueValueType.equals(TeleonomeConstants.DATATYPE_INTEGER)) {
						int value = Integer.parseInt(eventValueString);
						newValueDeneWord = Utils.createDeneWordJSONObject(eventValueDeneWordName, value, eventValueUnits, eventValueValueType, true);
						newEventDeneWordsJSONArray.put(newValueDeneWord);
					}else if(eventValueValueType.equals(TeleonomeConstants.DATATYPE_DOUBLE)) {
						double value = Double.parseDouble(eventValueString);
						newValueDeneWord = Utils.createDeneWordJSONObject(eventValueDeneWordName, value, eventValueUnits, eventValueValueType, true);
						newEventDeneWordsJSONArray.put(newValueDeneWord);
					}else if(eventValueValueType.equals(TeleonomeConstants.DATATYPE_LONG)) {
						long value = Long.parseLong(eventValueString);
						newValueDeneWord = Utils.createDeneWordJSONObject(eventValueDeneWordName, value, eventValueUnits, eventValueValueType, true);
						newEventDeneWordsJSONArray.put(newValueDeneWord);
					}

				}
			}
		}

		Object o=hypothalamus.aDenomeManager.getDeneWordAttributeByDeneWordTypeFromDene(eventJSONObject, TeleonomeConstants.MNEMOSYNE_OPERATION_INDEX_LABEL, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
		if(o!=null &&  o instanceof String) {
			eventMnemosyneOperationIndexPointer=(String)o;
			//
			// there are mnemosyne operations,
			// first load the dene that contains
			// the operations as denewords
			JSONObject mnemosyneOperationsDene = hypothalamus.aDenomeManager.getDeneByIdentity(new Identity(eventMnemosyneOperationIndexPointer));
			if(mnemosyneOperationsDene!=null ) {
				JSONObject  mnemosyneOperationDene;
				String mnemosyneOperationPointer="";
				JSONArray mnemosyneOperations = hypothalamus.aDenomeManager.getAllDeneWordAttributeByDeneWordTypeFromDene(mnemosyneOperationsDene, TeleonomeConstants.DENEWORD_TYPE_MNEMOSYNE_OPERATION, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
				logger.debug("mnemosyneOperationPointers=" + mnemosyneOperations);

				JSONArray mnemosyneOperationPointers = DenomeUtils.getAllDeneWordsFromDeneByDeneWordType(mnemosyneOperationsDene, TeleonomeConstants.DENEWORD_TYPE_MNEMOSYNE_OPERATION, TeleonomeConstants.DENEWORD_VALUE_ATTRIBUTE);
				logger.debug("mnemosyneOperationPointers=" + mnemosyneOperationPointers);

				JSONArray mnemosyneDenes = new JSONArray();
				for(int i=0;i<mnemosyneOperationPointers.length();i++) {
					mnemosyneOperationPointer = mnemosyneOperationPointers.getString(i);
					mnemosyneOperationDene = hypothalamus.aDenomeManager.getDeneByIdentity(new Identity(mnemosyneOperationPointer));
					mnemosyneDenes.put(mnemosyneOperationDene);
				}
				if(mnemosyneDenes.length()>0) {
					try {
						hypothalamus.aDenomeManager.executeMnemosyneOperations( mnemosyneDenes);
					} catch (InvalidMutation e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					} catch (JSONException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					} catch (IOException e) {
						// TODO Auto-generated catch block
						logger.warn(Utils.getStringException(e));
					}
				}
			}
		}
	}

	//
	// Parses an optional "ResetInfo=<reason>,<bootCount>,<prevUptimeSeconds>,<uptimeSeconds>"
	// segment (optionally followed by ",<freeHeap>,<minFreeHeap>,<maxAllocHeap>,<prevMinFreeHeap>")
	// out of a serial board's AsyncData response (optional -- boards whose
	// firmware doesn't send it are simply ignored). Keeps one Dene
	// per microcontroller in the Purpose "Microcontroller Reset Info" DeneChain,
	// and adds a "Microcontroller Reset" pathology when the uptime went backwards
	// since the last Async Cycle, i.e. the board reset in between -- so a reset
	// that nobody happened to see is still recorded, with its reason.
	//
	private void recordMicrocontrollerResetInfo(MicroController aMicroController, String line) {
		if(line==null) return;
		String marker = RESET_INFO_KEY + "=";
		int start = line.indexOf(marker);
		if(start<0) return;
		start += marker.length();
		int end = start;
		while(end<line.length() && line.charAt(end)!='|' && line.charAt(end)!='#') end++;
		String[] values = line.substring(start, end).trim().split(",");
		if(values.length<4) {
			logger.warn("could not parse ResetInfo from " + aMicroController.getName() + ": " + line);
			return;
		}
		String microControllerName = aMicroController.getName();
		try {
			String resetReason = values[0].trim();
			long bootCount = Long.parseLong(values[1].trim());
			long previousUptimeSeconds = Long.parseLong(values[2].trim());
			long uptimeSeconds = Long.parseLong(values[3].trim());
			//
			// Optional heap fields (bytes), appended 2026-10-05: free, lowest-since-boot,
			// largest allocatable block, and the lowest reached before the last reset
			// (-1 unknown). Older firmware sends only the first four values.
			//
			long freeHeap = values.length>4 ? Long.parseLong(values[4].trim()) : -1;
			long minFreeHeap = values.length>5 ? Long.parseLong(values[5].trim()) : -1;
			long maxAllocHeap = values.length>6 ? Long.parseLong(values[6].trim()) : -1;
			long previousMinFreeHeap = values.length>7 ? Long.parseLong(values[7].trim()) : -1;
			//
			// Optional microcontroller clock, appended 2026-10-06: its RTC local time as
			// yyyyMMddHHmmss. Compared with this computer's clock so a wrong microcontroller
			// clock (e.g. not switched to daylight saving time) shows up as an offset.
			//
			String microcontrollerTime = null;
			Long clockOffsetSeconds = null;
			if(values.length>8) {
				try {
					java.text.SimpleDateFormat rtcFormat = new java.text.SimpleDateFormat("yyyyMMddHHmmss");
					rtcFormat.setLenient(false);
					java.util.Date rtcDate = rtcFormat.parse(values[8].trim());
					microcontrollerTime = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(rtcDate);
					clockOffsetSeconds = Math.round((rtcDate.getTime() - System.currentTimeMillis()) / 1000.0);
				} catch(java.text.ParseException e) {
					logger.warn("could not parse microcontroller time '" + values[8] + "' from " + aMicroController.getName());
				}
			}
			String lastCrash = null;
			String crashMarker = "|" + CRASH_KEY + "=";
			int crashStart = line.indexOf(crashMarker);
			if(crashStart>=0) {
				crashStart += crashMarker.length();
				int crashEnd = line.indexOf('|', crashStart);
				lastCrash = (crashEnd<0 ? line.substring(crashStart) : line.substring(crashStart, crashEnd)).trim();
				if(lastCrash.isEmpty()) lastCrash = null;
			}

			Calendar cal = Calendar.getInstance();
			Calendar resetCal = Calendar.getInstance();
			resetCal.add(Calendar.SECOND, (int) -uptimeSeconds);
			String lastResetTimestamp = hypothalamus.simpleFormatter.format(resetCal.getTime());

			Long lastUptimeSeconds;
			synchronized(lastUptimeSecondsByMicroController) {
				lastUptimeSeconds = lastUptimeSecondsByMicroController.put(microControllerName, uptimeSeconds);
			}
			if(lastUptimeSeconds!=null && uptimeSeconds<lastUptimeSeconds) {
				//
				// The firmware only knows its previous uptime when RTC memory survived
				// the reset (not after POWERON/EN resets); fall back to the last uptime
				// we saw, which is at most one Async Cycle short of the real value.
				//
				long uptimeBeforeReset = previousUptimeSeconds>=0 ? previousUptimeSeconds : lastUptimeSeconds;
				logger.warn("Microcontroller " + microControllerName + " reset, reason=" + resetReason + " bootCount=" + bootCount + " uptimeBeforeReset=" + uptimeBeforeReset + "s, reset at about " + lastResetTimestamp);
				Vector<JSONObject> extraDeneWords = new Vector<JSONObject>();
				extraDeneWords.addElement(Utils.createDeneWordJSONObject(TeleonomeConstants.PATHOLOGY_EVENT_MILLISECONDS, "" + cal.getTime().getTime(), null, "long", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject(TeleonomeConstants.PATHOLOGY_EVENT_TIMESTAMP, hypothalamus.simpleFormatter.format(cal.getTime()), null, "String", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Microcontroller", microControllerName, null, "String", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Reset Reason", resetReason, null, "String", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Reset Timestamp", lastResetTimestamp, null, "String", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Uptime Before Reset Seconds", "" + uptimeBeforeReset, null, "long", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Boot Count", "" + bootCount, null, "long", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Min Free Heap Before Reset", "" + previousMinFreeHeap, null, "long", true));
				if(lastCrash!=null) extraDeneWords.addElement(Utils.createDeneWordJSONObject("Last Crash", lastCrash, null, "String", true));
				hypothalamus.aDenomeManager.addPurposePathologyDene(TeleonomeConstants.PATHOLOGY_MICROCONTROLLER_RESET,
						TeleonomeConstants.PATHOLOGY_MICROCONTROLLER_RESET,
						TeleonomeConstants.PATHOLOGY_LOCATION_MICROCONTROLLER, extraDeneWords);
			}

			JSONObject resetInfoDene = new JSONObject();
			resetInfoDene.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, microControllerName);
			JSONArray resetInfoDeneWords = new JSONArray();
			resetInfoDene.put("DeneWords", resetInfoDeneWords);
			resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Reset Reason", resetReason, null, TeleonomeConstants.DATATYPE_STRING, true));
			resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Last Reset Timestamp", lastResetTimestamp, null, TeleonomeConstants.DATATYPE_STRING, true));
			resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Boot Count", "" + bootCount, null, TeleonomeConstants.DATATYPE_LONG, true));
			resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Previous Uptime Seconds", "" + previousUptimeSeconds, null, TeleonomeConstants.DATATYPE_LONG, true));
			resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Uptime Seconds", "" + uptimeSeconds, null, TeleonomeConstants.DATATYPE_LONG, true));
			if(freeHeap>=0) {
				resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Free Heap", "" + freeHeap, "bytes", TeleonomeConstants.DATATYPE_LONG, true));
				resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Min Free Heap", "" + minFreeHeap, "bytes", TeleonomeConstants.DATATYPE_LONG, true));
				resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Max Alloc Heap", "" + maxAllocHeap, "bytes", TeleonomeConstants.DATATYPE_LONG, true));
				resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Previous Min Free Heap", "" + previousMinFreeHeap, "bytes", TeleonomeConstants.DATATYPE_LONG, true));
			}
			if(lastCrash!=null) {
				resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Last Crash", lastCrash, null, TeleonomeConstants.DATATYPE_STRING, true));
			}
			if(microcontrollerTime!=null) {
				resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Microcontroller Time", microcontrollerTime, null, TeleonomeConstants.DATATYPE_STRING, true));
				resetInfoDeneWords.put(DenomeUtils.buildDeneWordJSONObject("Clock Offset Seconds", "" + clockOffsetSeconds, "s", TeleonomeConstants.DATATYPE_LONG, true));
			}

			JSONObject resetInfoChain = new JSONObject();
			resetInfoChain.put(TeleonomeConstants.DENE_DENE_NAME_ATTRIBUTE, RESET_INFO_DENECHAIN_NAME);
			JSONArray resetInfoDenes = new JSONArray();
			resetInfoChain.put("Denes", resetInfoDenes);
			synchronized(resetInfoDeneByMicroController) {
				resetInfoDeneByMicroController.put(microControllerName, resetInfoDene);
				for(JSONObject dene : resetInfoDeneByMicroController.values()) {
					resetInfoDenes.put(dene);
				}
			}
			hypothalamus.aDenomeManager.removeDeneChain(TeleonomeConstants.NUCLEI_PURPOSE, RESET_INFO_DENECHAIN_NAME);
			hypothalamus.aDenomeManager.injectDeneChainIntoNucleus(TeleonomeConstants.NUCLEI_PURPOSE, resetInfoChain);
		} catch (NumberFormatException nfe) {
			logger.warn("could not parse ResetInfo from " + microControllerName + ": " + line + " " + Utils.getStringException(nfe));
		} catch (JSONException je) {
			logger.warn("could not record ResetInfo for " + microControllerName + ": " + Utils.getStringException(je));
		}
	}

	// Records a pathology dene when communication with a microcontroller
	// is broken (e.g. the async data poll below gave up after exhausting
	// its bounded retries), so a persistently unreachable device is visible
	// in the denome instead of only ever showing up as a warning in the log.
	private void reportMicrocontrollerCommunicationFailure(MicroController aMicroController, Exception e) {
		try {
			Calendar cal = Calendar.getInstance();
			Vector<JSONObject> extraDeneWords = new Vector<JSONObject>();
			extraDeneWords.addElement(Utils.createDeneWordJSONObject(TeleonomeConstants.PATHOLOGY_EVENT_MILLISECONDS, "" + cal.getTime().getTime(), null, "long", true));
			extraDeneWords.addElement(Utils.createDeneWordJSONObject(TeleonomeConstants.PATHOLOGY_EVENT_TIMESTAMP, hypothalamus.simpleFormatter.format(cal.getTime()), null, "String", true));
			extraDeneWords.addElement(Utils.createDeneWordJSONObject("Microcontroller", aMicroController.getName(), null, "String", true));
			extraDeneWords.addElement(Utils.createDeneWordJSONObject("Message", e.getMessage(), null, "String", true));
			hypothalamus.aDenomeManager.addPurposePathologyDene(TeleonomeConstants.PATHOLOGY_MICROCONTROLLER_COMMUNICATION_FAILED,
					TeleonomeConstants.PATHOLOGY_MICROCONTROLLER_COMMUNICATION_FAILED,
					TeleonomeConstants.PATHOLOGY_LOCATION_MICROCONTROLLER, extraDeneWords);
		} catch (JSONException je) {
			logger.warn(Utils.getStringException(je));
		}
	}
}
