package com.teleonome.framework.microcontroller.annabellemicrocontroller;



import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import org.apache.log4j.Logger;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Vector;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.teleonome.framework.TeleonomeConstants;
import com.teleonome.framework.denome.DenomeManager;
import com.teleonome.framework.denome.Identity;
import com.teleonome.framework.exception.PersistenceException;
import com.teleonome.framework.exception.ServletProcessingException;
import com.teleonome.framework.hypothalamus.Hypothalamus;
import com.teleonome.framework.persistence.PostgresqlPersistenceManager;
import com.teleonome.framework.utils.Utils;
                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             
public class AnnabelleReader extends BufferedReader{
	Logger logger;
	BufferedReader reader;
	String command="";
	DenomeManager aDenomeManager;
	PostgresqlPersistenceManager aDBManager;
	Hypothalamus hypothalamus;
	private String currentCommand="";
	//
	// Set before an AsyncData request (via AsyncDataCount, queried first) so
	// readLine() knows how many data lines to expect before the "Ok-" sentinel.
	// Without this, a corrupted/lost sentinel (e.g. from a stray debug line
	// landing mid-response) left the drain loop below with no bound at all --
	// it only gave up on repeated IOExceptions, never on a read that just never
	// arrives. -1 means "unknown", i.e. behave as before (sentinel-only exit).
	// See conversation 2026-07-16 (ChinampaMonitor Hypothalamus hangs).
	//
	private int expectedDataLineCount = -1;
	//
	// Rename detection for the serial-number guard in readLine() (2026-11-18): serial number ->
	// the different name it last reported, and how many records in a row reported it. Static so
	// the streak survives the reader being recreated when the serial port is reopened.
	//
	private static final int RENAME_CONFIRMATIONS = 3;
	private static final java.util.Map<String, String> RENAME_CANDIDATE_NAME = new java.util.concurrent.ConcurrentHashMap<String, String>();
	private static final java.util.Map<String, Integer> RENAME_CANDIDATE_COUNT = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
	//
	// AsyncData record budget (2026-12-19). The Pi asks Annabelle (firmware 30+) for "AsyncData#<n>", n from
	// recommendedAsyncDataLines(): what it can deserialize in ASYNC_DATA_TARGET_MILLIS at the measured cost
	// per line. Annabelle keeps the rest queued for the next AsyncData. Lines read but not yet deserialized
	// when the pulse asks the AsyncCycle to stop wait in ASYNC_CARRY_OVER and go first next time, so the
	// stop is quick (PulseThread exits Hypothalamus after 30 s) and nothing read is lost. Before this a 10 h
	// backlog (1457 records) went in one reply, at ~1 s a line: PulseThread exited Hypothalamus every cycle.
	// Static so they survive the reader being recreated when the port is reopened.
	//
	private static final int ASYNC_DATA_TARGET_MILLIS = 10000;
	private static final int ASYNC_DATA_MAX_LINES = 200;
	private static final int ASYNC_CARRY_OVER_MAX = 2000;
	private static final java.util.ArrayDeque<String> ASYNC_CARRY_OVER = new java.util.ArrayDeque<String>();
	private static volatile double asyncMillisPerLine = 1000;
	private java.util.function.BooleanSupplier stopRequested = null;
	public void setStopRequested(java.util.function.BooleanSupplier s) {
		stopRequested = s;
	}
	public static int recommendedAsyncDataLines() {
		int n = (int)(ASYNC_DATA_TARGET_MILLIS / Math.max(1.0, asyncMillisPerLine));
		synchronized(ASYNC_CARRY_OVER) {
			n -= ASYNC_CARRY_OVER.size();
		}
		return Math.max(0, Math.min(ASYNC_DATA_MAX_LINES, n));
	}
	private static boolean isAsyncDataCommand(String c) {
		return c!=null && (c.equals("AsyncData") || c.startsWith("AsyncData#"));
	}
	//
	// Moves every line still waiting in `drained` except the terminal Ok-/Failure one to ASYNC_CARRY_OVER.
	//
	private int deferAsyncLines(java.util.ArrayDeque<String> drained) {
		java.util.ArrayDeque<String> terminal = new java.util.ArrayDeque<String>();
		int deferred = 0;
		synchronized(ASYNC_CARRY_OVER) {
			for(String l : drained) {
				if(l.contains("Ok-") || l.contains("Failure")) {
					terminal.add(l);
				}else {
					ASYNC_CARRY_OVER.add(l);
					deferred++;
				}
			}
			while(ASYNC_CARRY_OVER.size()>ASYNC_CARRY_OVER_MAX) {
				ASYNC_CARRY_OVER.poll();
				logger.warn("AsyncData carry-over full (" + ASYNC_CARRY_OVER_MAX + " lines), dropped its oldest line");
			}
		}
		drained.clear();
		drained.addAll(terminal);
		return deferred;
	}
	public void setExpectedDataLineCount(int n) {
		expectedDataLineCount = n;
	}
	public AnnabelleReader(BufferedReader in ,Hypothalamus h,DenomeManager d, PostgresqlPersistenceManager db) {
		super(in);
		reader=in;
		hypothalamus=h;
		logger = Logger.getLogger(getClass().getName());
		aDenomeManager=d;
		aDBManager=db;
		// TODO Auto-generated constructor stub

	}

	public void close() throws IOException {
		logger.info("about to close AnnabellReader");
		//String trace = Utils.generateMethodTrace();
	//	logger.debug(trace);
		super.close();
	}
	public boolean ready() throws IOException {
		
		return reader.ready();
	}
	public void setCurrentCommand(String s) {
		command=s;
		
		logger.debug("setting , command:" + command);
		
	}
	public String readLine(){
		logger.debug("waiting for response for  command:" + command);
		if(command.equals(""))return "";
		if(command.startsWith(TeleonomeConstants.DELETE_TELEPATHON)) {
			logger.debug("returning because its delete telepathon");
			return "Ok";
		}
		
		if(command.startsWith(TeleonomeConstants.DELETE_STALE_TELEPATHONS)) {
			logger.debug("returning because its delete stale telepathon");
			return "Ok";
		}

		if(command.startsWith(TeleonomeConstants.RENAME_TELEPATHON)) {
			logger.debug("returning because its rename telepathon");
			return "Ok";
		}

		String line="", className;
		int counter=0;
		int maxTries=10;
		int linesRead=0;
		//
		// Neither maxTries (IOExceptions only) nor expectedDataLineCount (opt-in,
		// only set before AsyncDataCount-style requests) bounds a degraded/noisy
		// radio link that keeps producing plausible-looking lines that never hit
		// an "Ok-"/"Failure" sentinel -- this loop could otherwise drain lines
		// indefinitely, relying entirely on PulseThread's blunt 30s whole-process
		// watchdog to notice and kill Hypothalamus. Give it its own deadline so a
		// stuck read fails fast, here, at the actual point of failure. This has to
		// be an INACTIVITY timeout, reset on every successfully-read line, not a
		// fixed deadline for the whole call -- AsyncData can legitimately emit one
		// line per queued record across six device queues (see MappedBusThread's
		// AsyncDataCount comment), and at 115200 baud a real backlog after a radio
		// outage (already seen repeatedly on this host today) can easily take
		// longer than 10s to drain even though every line is arriving fine. A flat
		// deadline would kill exactly the bulk catch-up transfer you want to
		// survive; measuring silence instead of total duration only catches an
		// actually-wedged read. See conversation 2026-08-04 (ChinampaMonitor
		// AsyncCycle wedges).
		//
		long readLineDeadlineMillis = System.currentTimeMillis() + 10000;
		String deserializer, deviceName;
		String[] tokens;
		boolean keepGoing=true;
		AnnabelleDeserializer cc;
		JSONObject telepathon = null;
		boolean appendString=false;
		boolean processString=false;
		//
		// AsyncDataCount replies with the count on its own line, then a separate
		// "Ok-AsyncDataCount" sentinel line. The sentinel-only match below would
		// otherwise return "Ok-AsyncDataCount" itself and silently drop the count
		// line as an unrecognized line -- capture it here instead.
		//
		String capturedAsyncDataCountValue = null;
		String capturedQueueStatusValue = null;
		//
		// AsyncData: read the whole reply off the port first, then deserialize it (2026-12-18).
		// Deserializing a line takes ~0.5 s (denome + Postgres), and Annabelle sends the whole reply
		// at once, so the rest of it waited in the ~4 KB Linux tty buffer -- the CP2104 has no flow
		// control, so every reply over ~4.6 KB lost its tail (about 1 AsyncData in 4, each ending in
		// "readLine saw no forward progress"). The lost lines were already off Annabelle's queues:
		// sensor records and her 5-day forecast line (always last, so the "Weather Forecast" Dene went
		// 10 h stale) were gone for good.
		//
		java.util.ArrayDeque<String> drained = null;
		boolean isAsyncData = isAsyncDataCommand(command);
		boolean asyncDeferred = false;
		int asyncLinesProcessed = 0, asyncCarriedIn = 0;
		long asyncProcessStart = 0;
		if(isAsyncData) {
			drained = drainResponse(maxTries);
			// lines left over from the last AsyncData go first (2026-12-19, see ASYNC_CARRY_OVER)
			synchronized(ASYNC_CARRY_OVER) {
				asyncCarriedIn = ASYNC_CARRY_OVER.size();
				java.util.Iterator<String> it = ASYNC_CARRY_OVER.descendingIterator();
				while(it.hasNext()) drained.addFirst(it.next());
				ASYNC_CARRY_OVER.clear();
			}
			asyncProcessStart = System.currentTimeMillis();
		}
		while(keepGoing) {
			try {
				String rawLine;
				if(drained!=null) {
					if(!asyncDeferred && stopRequested!=null && stopRequested.getAsBoolean()) {
						// the pulse wants the serial thread back: finish with the terminal line, keep the rest
						asyncDeferred = true;
						int deferred = deferAsyncLines(drained);
						if(deferred>0) logger.info("AsyncCycle asked to stop -- " + deferred + " AsyncData line(s) kept for the next AsyncData");
					}
					rawLine = drained.poll();
					if(rawLine==null) {
						//
						// drainResponse() stopped without a terminal Ok-/Failure line (port silent for
						// 10 s, too many read errors, or the stream closed): same outcome as the
						// inactivity deadline below.
						//
						logger.warn("readLine saw no forward progress for 10s (" + linesRead + " line(s) read so far, no terminal Ok-/Failure line) -- likely a wedged read, giving up on this response");
						line=null;
						keepGoing=false;
						appendString=false;
						continue;
					}
				}else {
					rawLine = reader.readLine();
				}
				if(rawLine==null) {
					logger.warn("underlying reader returned null (stream closed?), giving up on this response");
					line=null;
					keepGoing=false;
					appendString=false;
					continue;
				}
				if(appendString) {
					line = line + rawLine.replaceAll("\u0000", "");
				}else {
					line = rawLine.replaceAll("\u0000", "");
				}
				linesRead++;
				//
				// Forward progress -- push the deadline out another 10s so a large
				// but healthily-progressing transfer never trips it, no matter how
				// long the whole response takes.
				//
				readLineDeadlineMillis = System.currentTimeMillis() + 10000;

				logger.debug("line 63, received line=" + line);
				if((command.startsWith("GetCommandCode") || command.startsWith("GetDigitalGeppettoCommandCode"))
						&& line.trim().matches("\\d{6}")) {
					//
					// The firmware answers GetCommandCode with the bare 6-digit code and no Ok-
					// sentinel, so this loop used to swallow it as data and the caller fell back to
					// 999999 - every internal command was then rejected. Only showed once Annabelle
					// became the mother microcontroller (2026-11-18); before that the Pi made codes.
					//
					line = line.trim();
					keepGoing=false;
					appendString=false;
				}else if(line.contains("Ok-") || line.contains("Failure"))
				{
					keepGoing=false;
					appendString=false;
				}else if(drained==null && expectedDataLineCount>=0 && linesRead>expectedDataLineCount+1) {
					// (drained: drainResponse() already applied this bound, and carried-over lines are extra)
					//
					// We were told (via AsyncDataCount) to expect at most
					// expectedDataLineCount data lines plus one terminal "Ok-"/"Failure"
					// line. Blowing past that without hitting the sentinel means it was
					// lost or corrupted (e.g. an unrelated debug line interleaved into
					// the stream) -- stop waiting rather than draining forever.
					//
					logger.warn("exceeded expected line count (" + expectedDataLineCount + " data lines) without seeing a terminal Ok-/Failure line, giving up on this response after " + linesRead + " lines");
					keepGoing=false;
					appendString=false;
				}else if(command.equals("AsyncDataCount") && capturedAsyncDataCountValue==null) {
					capturedAsyncDataCountValue = line.trim();
				}else if(command.equals("AsyncDataCount") && line.startsWith("QueueStatus#") && capturedQueueStatusValue==null) {
					//
					// Per-type available/dropped/flash-health-days breakdown, added
					// 2026-08-04 (see conversation) -- the second line of the
					// AsyncDataCount reply, after the bare total captured above and
					// before the "Ok-AsyncDataCount" sentinel.
					//
					capturedQueueStatusValue = line.trim();
				}else {
					tokens = line.split("#");
					deserializer=tokens[0];
					logger.debug("line 90, deserializer=" + deserializer);
					int l = "deserializer".length();
					 processString=false;
					if(deserializer.length()>l) {
						
						if(tokens.length>46 && deserializer.contains("DigitalStablesDataDeserializer")) {
							deserializer="DigitalStablesDataDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>24 && deserializer.contains("SeedlingMonitorDataDeserializer")) {
							deserializer="SeedlingMonitorDataDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>35 && deserializer.contains("ChinampaDataDeserializer")) {
							deserializer="ChinampaDataDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>8 && deserializer.contains("CommaRecordDeserializer")) {
							deserializer="CommaRecordDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>=GloriaDataDeserializer.TOKEN_COUNT && deserializer.contains("GloriaDataDeserializer")) {
							// Gloria solar pump controller (2026-11-26; it came as LangleyDataDeserializer before)
							deserializer="GloriaDataDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>=SensorSampleDeserializer.TOKEN_COUNT && deserializer.contains("SensorSampleDeserializer")) {
							// a soil / rain sample from any device (2026-11-26): a "Sensor <model> <address>" Dene
							deserializer="SensorSampleDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>27 && deserializer.contains("LangleyDataDeserializer")) {
							deserializer="LangleyDataDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>=VitalSignsDeserializer.TOKEN_COUNT && deserializer.contains("VitalSignsDeserializer")) {
							deserializer="VitalSignsDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>=PowerProfileDeserializer.TOKEN_COUNT && deserializer.contains("PowerProfileDeserializer")) {
							deserializer="PowerProfileDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>=AnnabelleStatusDeserializer.TOKEN_COUNT && deserializer.contains("AnnabelleStatusDeserializer")) {
							// Annabelle's own status (2026-11-01, firmware 10): becomes the telepathon "Annabelle"
							deserializer="AnnabelleStatusDeserializer";
							processString=true;
							appendString=false;
						}else if(tokens.length>WeatherForecastDeserializer.HEADER_TOKENS && deserializer.contains("WeatherForecastDeserializer")) {
							// Annabelle's 5-day forecast (2026-11-12, firmware 14): the "Weather Forecast" Dene of her telepathon
							deserializer="WeatherForecastDeserializer";
							processString=true;
							appendString=false;
						}else if(deserializer.contains("DeviceIdentityDeserializer")) {
							// token count checked by the deserializer itself (split keeps empty strings there)
							deserializer="DeviceIdentityDeserializer";
							processString=true;
							appendString=false;
						}
					}
					
					if(processString) {
						asyncLinesProcessed++;
						try {	    
							className = "com.teleonome.framework.microcontroller.annabellemicrocontroller." + deserializer;
							logger.debug("className for deserializer =" + className);
							AnnabelleDeserializer annabellDeserializer = AnnabelleDeserializerFactory.createAnnabellDeserializer(className);
							if(annabellDeserializer!=null) {
								annabellDeserializer.setMnemosyneManager(aDenomeManager.getMnemosyneManager());
								String teleonomeName = aDenomeManager.getDenomeName();

								if(annabellDeserializer instanceof VitalSignsDeserializer) {
									JSONObject vitalSignsDene = annabellDeserializer.deserialise(teleonomeName, line);
									if(vitalSignsDene != null) {
										applyVitalSigns((VitalSignsDeserializer)annabellDeserializer, vitalSignsDene);
									}
								} else if(annabellDeserializer instanceof PowerProfileDeserializer) {
									JSONObject powerProfileDene = annabellDeserializer.deserialise(teleonomeName, line);
									if(powerProfileDene != null) {
										applySerialDene(((PowerProfileDeserializer)annabellDeserializer).getSerialNumber(), powerProfileDene, TeleonomeConstants.TELEPATHON_DENE_POWER_PROFILE);
									}
								} else if(annabellDeserializer instanceof WeatherForecastDeserializer) {
									JSONObject forecastDene = annabellDeserializer.deserialise(teleonomeName, line);
									if(forecastDene != null) {
										applySerialDene(((WeatherForecastDeserializer)annabellDeserializer).getSerialNumber(), forecastDene, WeatherForecastDeserializer.DENE_NAME);
									}
								} else if(annabellDeserializer instanceof SensorSampleDeserializer) {
									JSONObject sampleDene = annabellDeserializer.deserialise(teleonomeName, line);
									if(sampleDene != null) {
										SensorSampleDeserializer ssd = (SensorSampleDeserializer)annabellDeserializer;
										applySerialDene(ssd.getSerialNumber(), sampleDene, ssd.getDeneName());
									}
								} else if(annabellDeserializer instanceof DeviceIdentityDeserializer) {
									JSONObject deviceIdentityDene = annabellDeserializer.deserialise(teleonomeName, line);
									if(deviceIdentityDene != null) {
										applyDeviceIdentity((DeviceIdentityDeserializer)annabellDeserializer, deviceIdentityDene);
									}
								} else if(annabellDeserializer instanceof CommaRecordDeserializer) {
									JSONObject commaData = annabellDeserializer.deserialise(teleonomeName, line);
									long sourceoriginaltime = annabellDeserializer.getSourceoriginaltime();
									if(commaData != null && commaData.has("devicename") && commaData.has("serialnumber")) {
										String devicename = commaData.getString("devicename");
										String serialnumber = commaData.getString("serialnumber");
										if(aDenomeManager.isKnownTelepathonDevice(devicename, serialnumber)) {
											try {
												aDenomeManager.storeCommaRecord(sourceoriginaltime, devicename, commaData);
											} catch (PersistenceException e) {
												logger.warn(Utils.getStringException(e));
											}
										} else {
											logger.warn("CommaRecord rejected — no known device with name='" + devicename + "' serialnumber='" + serialnumber + "'");
										}
									} else {
										logger.debug("CommaRecordDeserializer returned empty result for: " + line);
									}
								} else {
									telepathon = annabellDeserializer.deserialise(teleonomeName,line);
									long sourceoriginaltime = annabellDeserializer.getSourceoriginaltime();
									if(telepathon!=null && telepathon.has(TeleonomeConstants.DENE_NAME_ATTRIBUTE)) {
										String telepathonName = telepathon.getString(TeleonomeConstants.DENE_NAME_ATTRIBUTE);
										// Occasional serial-line corruption truncates/garbles the device name
										// token (e.g. "TopTank" -> "TOPT", "Chinampa" -> "ghSUMP") while the
										// serial number token survives intact -- observed 2026-07-21/22, two
										// bad rows landed in telepathon_2026_7_21 as their own phantom
										// telepathons. Where the deserializer reports a Serial Number, reject
										// only if that serial number is already registered under a *different*
										// name (the actual corruption signature) -- a serial number never seen
										// before is treated as a legitimate new device and allowed to bootstrap
										// its own DeneChain. (An earlier version of this guard required an
										// exact name+serial match against an already-known telepathon, which
										// deadlocked every brand-new device: it could never become "known"
										// without first being accepted. Fixed 2026-07-24.) Deserializers that
										// don't report a Serial Number keep the prior unvalidated behaviour.
										boolean accept = true;
										if (telepathon.has("Serial Number")) {
											String serialNumber = telepathon.getString("Serial Number");
											String knownName = aDenomeManager.getKnownNameForSerial(serialNumber);
											accept = (knownName == null) || knownName.equals(telepathonName);
											if (accept) {
												RENAME_CANDIDATE_NAME.remove(serialNumber);
												RENAME_CANDIDATE_COUNT.remove(serialNumber);
											} else {
												//
												// A real rename (2026-11-18: HorseTrough reflashed and renamed FlowCross at
												// the factory) looks exactly like corruption to the check above, and was
												// rejected forever. Corruption garbles the name differently each time;
												// a rename repeats the same new name. So accept the new name once it has
												// arrived RENAME_CONFIRMATIONS times in a row for this serial number, and
												// rename the existing DeneChain in place (keeps its Vital Signs / Device
												// Identity / Power Profile Denes, which are carried over below).
												//
												int count = telepathonName.equals(RENAME_CANDIDATE_NAME.get(serialNumber))
														? RENAME_CANDIDATE_COUNT.get(serialNumber) + 1 : 1;
												RENAME_CANDIDATE_NAME.put(serialNumber, telepathonName);
												RENAME_CANDIDATE_COUNT.put(serialNumber, count);
												if (count >= RENAME_CONFIRMATIONS) {
													JSONObject oldChain = aDenomeManager.getDenomicElementByIdentity(
															new Identity(aDenomeManager.getDenomeName(), TeleonomeConstants.NUCLEI_TELEPATHONS, knownName));
													if (oldChain != null) {
														oldChain.put(TeleonomeConstants.DENE_NAME_ATTRIBUTE, telepathonName);
													}
													RENAME_CANDIDATE_NAME.remove(serialNumber);
													RENAME_CANDIDATE_COUNT.remove(serialNumber);
													accept = true;
													logger.warn("Telepathon renamed -- serialnumber='" + serialNumber + "' reported name='"
															+ telepathonName + "' in " + count + " consecutive records, accepting it in place of '"
															+ knownName + "'" + (oldChain == null ? " (old DeneChain not found)" : ""));
												} else {
													logger.warn("Telepathon record rejected -- serialnumber='" + serialNumber
															+ "' is already registered under name='" + knownName
															+ "' but this record reports name='" + telepathonName
															+ "' (corrupted device-name token, or a rename: " + count + "/" + RENAME_CONFIRMATIONS
															+ " consecutive records needed to accept it): " + line);
												}
											}
										}
										if (accept) {
											//
											// A data record replaces the device's whole chain - keep the "Vital Signs"
											// Dene (updated separately, see applyVitalSigns) so it isn't wiped every
											// pulse, and so the stored history row carries it too.
											//
											carryOverVitalSigns(telepathonName, telepathon);
											carryOverDene(telepathonName, telepathon, TeleonomeConstants.TELEPATHON_DENE_DEVICE_IDENTITY);
											carryOverDene(telepathonName, telepathon, TeleonomeConstants.TELEPATHON_DENE_POWER_PROFILE);
											// Annabelle's forecast (2026-11-12): every status line carries the latest one, so it is
											// stored with it and reaches devices.digitalstables.com through the outbox
											carryOverDene(telepathonName, telepathon, WeatherForecastDeserializer.DENE_NAME);
											// RS485 sensor samples (SensorSampleDeserializer, 2026-11-26): one "Sensor ..." Dene per sensor
											carryOverDenesStartingWith(telepathonName, telepathon, "Sensor ");
											//
											// Idempotency guard, added 2026-08-04 (see conversation).
											// storeTelepathon() below is already safe to call twice for
											// the same reading (it checks for an existing row before
											// inserting), but this live-state overwrite wasn't -- a
											// duplicate or out-of-order record (a LoRa repeater
											// re-transmitting a packet it heard from the origin device,
											// or Annabelle's flash overflow tier resending a backlog
											// after an interrupted drain) could otherwise regress the
											// live denome to a stale reading after a newer one already
											// landed. Skip the live-state overwrite when what's already
											// there is at least as fresh; history still gets stored
											// either way, below.
											//
											long existingSecondsTime = -1;
											try {
												existingSecondsTime = aDenomeManager.getTelepathonSecondsTime(telepathonName);
											} catch (JSONException je) {
												logger.warn("could not check existing telepathon timestamp for '" + telepathonName + "': " + Utils.getStringException(je));
											}
											if (existingSecondsTime >= sourceoriginaltime) {
												logger.debug("Telepathon '" + telepathonName + "' record (sourceoriginaltime=" + sourceoriginaltime
														+ ") is not newer than current live state (Seconds Time=" + existingSecondsTime
														+ ") -- skipping live-state overwrite, likely a repeater or overflow-resend duplicate");
											} else {
												aDenomeManager.removeDeneChain(TeleonomeConstants.NUCLEI_TELEPATHONS, telepathonName);
												aDenomeManager. injectDeneChainIntoNucleus(TeleonomeConstants.NUCLEI_TELEPATHONS,telepathon);
											}
											try {
												aDenomeManager.storeTelepathon(sourceoriginaltime,  telepathonName,  telepathon);
											} catch (PersistenceException e) {
												logger.warn(Utils.getStringException(e));
											}
											// 2026-10-30: queued for devices.digitalstables.com when the Denome has
											// "Upload To DigitalStables" = true; once per (serial, secondsTime), so a
											// repeater or overflow-resend copy is not queued twice. Never throws.
											com.teleonome.framework.microcontroller.digitalstablespublisher.DevicesOutbox.addReading(aDenomeManager, telepathon, sourceoriginaltime);
											hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_TELEPATHON_STATUS, telepathon.toString());
										}
									}else {
										logger.debug("Error deserializing " + line);
									}
								}

							}else {
								logger.debug("className=" + className + " does not existis");
							}
							
						} catch (ServletProcessingException e) {
							// TODO Auto-generated catch block
							logger.warn(Utils.getStringException(e));
						}
					}
				}
				//
				// now process
			}catch(IOException e) {
				logger.warn("Exception reading line, counter=" + counter);
				logger.warn(Utils.getStringException(e));
				counter++;
			}
			if(counter>maxTries) {
				keepGoing=false;
			}
			// (drained: the port was already read to the end, and deserializing can take longer than 10 s)
			if(keepGoing && drained==null && System.currentTimeMillis()>readLineDeadlineMillis) {
				logger.warn("readLine saw no forward progress for 10s (" + linesRead + " line(s) read so far, no terminal Ok-/Failure line) -- likely a wedged read, giving up on this response");
				keepGoing=false;
				appendString=false;
				line=null;
			}
		}
		     
		if(isAsyncData && asyncLinesProcessed>0) {
			long took = System.currentTimeMillis() - asyncProcessStart;
			double perLine = (double)took / asyncLinesProcessed;
			asyncMillisPerLine = 0.7*asyncMillisPerLine + 0.3*perLine;
			int carried;
			synchronized(ASYNC_CARRY_OVER) { carried = ASYNC_CARRY_OVER.size(); }
			logger.info("AsyncData: deserialized " + asyncLinesProcessed + " line(s) (" + asyncCarriedIn + " carried over) in "
					+ took + " ms, " + Math.round(perLine) + " ms/line (average " + Math.round(asyncMillisPerLine)
					+ "), " + carried + " kept for the next AsyncData");
		}
		logger.debug("the response is:   " + line);
		expectedDataLineCount = -1;
		String cleaned="";
		if(line==null) {
			cleaned="";
		}else if(isAsyncData) {
			//
			// Must be checked before the telepathon shortcut below -- DSD (or any
			// non-Comma type) is almost always present in a real AsyncData batch,
			// which leaves `telepathon` non-null with a "Name" field by the time
			// the sentinel line is reached, so that branch would otherwise hijack
			// and discard the per-type downloaded-counts now appended to
			// "Ok-AsyncData#..." (added 2026-08-04), replacing it with an
			// unrelated leftover telepathon JSON blob. Return the raw sentinel
			// line as-is so the caller (MappedBusThread) can parse it directly.
			//
			cleaned = line;
		}else if(line.contains("Ok-") && telepathon!=null && telepathon.has(TeleonomeConstants.DENE_NAME_ATTRIBUTE)) {
			cleaned=line.substring(line.indexOf("Ok-"));;
			cleaned=TeleonomeConstants.HEART_TOPIC_TELEPATHON_STATUS+"#"+telepathon.toString();
		}else if(line.contains("Read fail") && line.contains("#")){
			cleaned=line.substring(line.lastIndexOf("fail")+4);
		}else if(command.equals("AsyncDataCount")) {
			cleaned = "AsyncDataCount#" + (capturedAsyncDataCountValue!=null ? capturedAsyncDataCountValue : "")
				+ (capturedQueueStatusValue!=null ? ("|" + capturedQueueStatusValue) : "");
		}else if(command.equals("GetSensorData")) {
			//
			// AnnabelleWriter translated GetSensorData into a Ping - Ok-Ping
			// means the serial link is alive, anything else (including an
			// empty line from maxTries being exceeded above) means it isn't.
			//
			cleaned = line.contains("Ok-Ping") ? "true" : "false";
		}else {
			cleaned=line;
		}
		logger.debug("cleaned:  " + cleaned);

		return cleaned;
	}
	
	//
	// Reads a whole AsyncData reply off the serial port, without processing it, so the tty buffer
	// never fills (see readLine). Stops after the terminal Ok-/Failure line, after
	// expectedDataLineCount data lines + 1 (as readLine does), when the port has been silent for
	// 10 s, after maxTries read errors, or when the stream closes. readLine then works through the
	// returned lines as if it were reading them; with no terminal line among them it gives up the
	// same way an inactivity timeout does.
	//
	private java.util.ArrayDeque<String> drainResponse(int maxTries) {
		java.util.ArrayDeque<String> lines = new java.util.ArrayDeque<String>();
		long deadline = System.currentTimeMillis() + 10000;
		int errors = 0;
		while(true) {
			String raw;
			try {
				raw = reader.readLine();
			}catch(IOException e) {
				logger.warn("Exception reading line, counter=" + errors);
				logger.warn(Utils.getStringException(e));
				errors++;
				if(errors>maxTries || System.currentTimeMillis()>deadline) break;
				continue;
			}
			if(raw==null) {
				logger.warn("underlying reader returned null (stream closed?) while draining AsyncData, " + lines.size() + " line(s) read");
				break;
			}
			lines.add(raw);
			deadline = System.currentTimeMillis() + 10000;
			if(raw.contains("Ok-") || raw.contains("Failure")) break;
			if(expectedDataLineCount>=0 && lines.size()>expectedDataLineCount+1) break;
		}
		logger.debug("drained AsyncData reply: " + lines.size() + " line(s)");
		return lines;
	}

	//
	// Vital signs (added 2026-10-05) - see VitalSignsDeserializer. The record is placed as the
	// "Vital Signs" Dene of the device's existing telepathon chain (resolved by serial number).
	// Its history is stored through the next data record's chain (carryOverVitalSigns), so no
	// vital-signs-only rows ever become a device's "latest reading".
	//
	private void applyVitalSigns(VitalSignsDeserializer vitalSignsDeserializer, JSONObject vitalSignsDene) {
		String serialNumber = vitalSignsDeserializer.getSerialNumber();
		String telepathonName = aDenomeManager.getKnownNameForSerial(serialNumber);
		if (telepathonName == null || telepathonName.isEmpty()) {
			logger.warn("Vital signs for unknown serial number '" + serialNumber + "' dropped - vital signs never create telepathons");
			return;
		}
		try {
			JSONObject liveChain = aDenomeManager.getTelepathonDeneChain(telepathonName);
			if (liveChain == null) {
				logger.debug("Vital signs for '" + telepathonName + "' dropped - no live telepathon chain yet");
				return;
			}
			JSONObject chain = new JSONObject(liveChain.toString());
			JSONArray denes = chain.getJSONArray("Denes");
			JSONObject previous = null;
			int previousIndex = -1;
			for (int i = 0; i < denes.length(); i++) {
				if (TeleonomeConstants.TELEPATHON_DENE_VITAL_SIGNS.equals(denes.getJSONObject(i).optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE))) {
					previous = denes.getJSONObject(i);
					previousIndex = i;
					break;
				}
			}

			//
			// Delivery rate from sequence gaps, within one reset (the device restarts seq at a reset).
			// The same seq again is Annabelle relaying the same record twice - counts unchanged.
			//
			long resetCount = vitalSignsDeserializer.getResetCount();
			long seq = vitalSignsDeserializer.getSeq();
			long received = 1, missed = 0;
			long previousResetCount = previous == null ? -1 : deneWordLong(previous, "Reset Count", -1);
			if (previous != null && previousResetCount == resetCount) {
				long previousSeq = deneWordLong(previous, "Sequence", -1);
				long previousReceived = deneWordLong(previous, "Records Received", 0);
				long previousMissed = deneWordLong(previous, "Records Missed", 0);
				if (seq == previousSeq) {
					received = previousReceived;
					missed = previousMissed;
				} else {
					received = previousReceived + 1;
					missed = previousMissed + Math.max(0, seq - previousSeq - 1);
				}
			}
			JSONArray words = vitalSignsDene.getJSONArray("DeneWords");
			words.put(com.teleonome.framework.denome.DenomeUtils.buildDeneWordJSONObject("Records Received", "" + received, null, TeleonomeConstants.DATATYPE_LONG, true));
			words.put(com.teleonome.framework.denome.DenomeUtils.buildDeneWordJSONObject("Records Missed", "" + missed, null, TeleonomeConstants.DATATYPE_LONG, true));
			double deliveryPercent = Math.round(1000.0 * received / (received + missed)) / 10.0;
			words.put(com.teleonome.framework.denome.DenomeUtils.buildDeneWordJSONObject("Delivery Percent", "" + deliveryPercent, "%", TeleonomeConstants.DATATYPE_DOUBLE, true));

			//
			// A higher reset count than last time = the device reset in between. Not raised the first
			// time a device's vital signs are seen (nothing to compare with).
			//
			if (previousResetCount >= 0 && resetCount > previousResetCount) {
				String resetTimestamp = new SimpleDateFormat("dd/MM/yy HH:mm").format(new Date(vitalSignsDeserializer.getLastResetTime() * 1000L));
				logger.warn("Telepathon " + telepathonName + " reset, reason=" + vitalSignsDeserializer.getLastResetReasonName() + " at " + resetTimestamp + " (reset count " + previousResetCount + " -> " + resetCount + ")");
				long nowMillis = System.currentTimeMillis();
				Vector<JSONObject> extraDeneWords = new Vector<JSONObject>();
				extraDeneWords.addElement(Utils.createDeneWordJSONObject(TeleonomeConstants.PATHOLOGY_EVENT_MILLISECONDS, "" + nowMillis, null, "long", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject(TeleonomeConstants.PATHOLOGY_EVENT_TIMESTAMP, new SimpleDateFormat("dd/MM/yy HH:mm").format(new Date(nowMillis)), null, "String", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Telepathon", telepathonName, null, "String", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Reset Reason", vitalSignsDeserializer.getLastResetReasonName(), null, "String", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Reset Timestamp", resetTimestamp, null, "String", true));
				extraDeneWords.addElement(Utils.createDeneWordJSONObject("Reset Count", "" + resetCount, null, "long", true));
				aDenomeManager.addPurposePathologyDene(TeleonomeConstants.PATHOLOGY_TELEPATHON_RESET,
						TeleonomeConstants.PATHOLOGY_TELEPATHON_RESET,
						TeleonomeConstants.PATHOLOGY_LOCATION_TELEPATHON, extraDeneWords);
			}

			if (previousIndex >= 0) {
				denes.put(previousIndex, vitalSignsDene);
			} else {
				denes.put(vitalSignsDene);
			}
			aDenomeManager.removeDeneChain(TeleonomeConstants.NUCLEI_TELEPATHONS, telepathonName);
			aDenomeManager.injectDeneChainIntoNucleus(TeleonomeConstants.NUCLEI_TELEPATHONS, chain);
			hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_TELEPATHON_STATUS, chain.toString());
		} catch (JSONException e) {
			logger.warn("could not apply vital signs for " + telepathonName + ": " + Utils.getStringException(e));
		}
	}

	//
	// Device identity (added 2026-10-07) - see DeviceIdentityDeserializer. Placed as the "Device
	// Identity" Dene of the device's existing telepathon chain, like the vital signs, and carried
	// over into each data record's chain (carryOverDene) so it survives every pulse.
	//
	private void applyDeviceIdentity(DeviceIdentityDeserializer deviceIdentityDeserializer, JSONObject deviceIdentityDene) {
		String serialNumber = deviceIdentityDeserializer.getSerialNumber();
		String telepathonName = aDenomeManager.getKnownNameForSerial(serialNumber);
		if (telepathonName == null || telepathonName.isEmpty()) {
			logger.warn("Device identity for unknown serial number '" + serialNumber + "' dropped - device identity never creates telepathons");
			return;
		}
		try {
			JSONObject liveChain = aDenomeManager.getTelepathonDeneChain(telepathonName);
			if (liveChain == null) {
				logger.debug("Device identity for '" + telepathonName + "' dropped - no live telepathon chain yet");
				return;
			}
			JSONObject chain = new JSONObject(liveChain.toString());
			JSONArray denes = chain.getJSONArray("Denes");
			int previousIndex = -1;
			for (int i = 0; i < denes.length(); i++) {
				if (TeleonomeConstants.TELEPATHON_DENE_DEVICE_IDENTITY.equals(denes.getJSONObject(i).optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE))) {
					previousIndex = i;
					break;
				}
			}
			if (previousIndex >= 0) {
				denes.put(previousIndex, deviceIdentityDene);
			} else {
				denes.put(deviceIdentityDene);
			}
			aDenomeManager.removeDeneChain(TeleonomeConstants.NUCLEI_TELEPATHONS, telepathonName);
			aDenomeManager.injectDeneChainIntoNucleus(TeleonomeConstants.NUCLEI_TELEPATHONS, chain);
			hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_TELEPATHON_STATUS, chain.toString());
		} catch (JSONException e) {
			logger.warn("could not apply device identity for " + telepathonName + ": " + Utils.getStringException(e));
		}
	}

	//
	// Generic form of applyDeviceIdentity for serial-keyed device Denes (Power Profile, added
	// 2026-10-12): replaces or adds the Dene called deneName in the device's live telepathon chain.
	// Never creates a telepathon - the device's data pulses do that.
	//
	private void applySerialDene(String serialNumber, JSONObject newDene, String deneName) {
		String telepathonName = aDenomeManager.getKnownNameForSerial(serialNumber);
		if (telepathonName == null || telepathonName.isEmpty()) {
			logger.warn(deneName + " for unknown serial number '" + serialNumber + "' dropped - it never creates telepathons");
			return;
		}
		try {
			JSONObject liveChain = aDenomeManager.getTelepathonDeneChain(telepathonName);
			if (liveChain == null) {
				logger.debug(deneName + " for '" + telepathonName + "' dropped - no live telepathon chain yet");
				return;
			}
			JSONObject chain = new JSONObject(liveChain.toString());
			JSONArray denes = chain.getJSONArray("Denes");
			int previousIndex = -1;
			for (int i = 0; i < denes.length(); i++) {
				if (deneName.equals(denes.getJSONObject(i).optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE))) {
					previousIndex = i;
					break;
				}
			}
			if (previousIndex >= 0) {
				denes.put(previousIndex, newDene);
			} else {
				denes.put(newDene);
			}
			aDenomeManager.removeDeneChain(TeleonomeConstants.NUCLEI_TELEPATHONS, telepathonName);
			aDenomeManager.injectDeneChainIntoNucleus(TeleonomeConstants.NUCLEI_TELEPATHONS, chain);
			hypothalamus.publishToHeart(TeleonomeConstants.HEART_TOPIC_TELEPATHON_STATUS, chain.toString());
		} catch (JSONException e) {
			logger.warn("could not apply " + deneName + " for " + telepathonName + ": " + Utils.getStringException(e));
		}
	}

	// Copies the live chain's "Vital Signs" Dene into a freshly deserialized data chain.
	private void carryOverVitalSigns(String telepathonName, JSONObject telepathon) {
		carryOverDene(telepathonName, telepathon, TeleonomeConstants.TELEPATHON_DENE_VITAL_SIGNS);
	}

	// Copies the live chain's Dene called deneName into a freshly deserialized data chain, unless
	// the new chain already has one.
	private void carryOverDene(String telepathonName, JSONObject telepathon, String deneName) {
		try {
			JSONObject liveChain = aDenomeManager.getTelepathonDeneChain(telepathonName);
			if (liveChain == null || !liveChain.has("Denes") || !telepathon.has("Denes")) return;
			JSONArray newDenes = telepathon.getJSONArray("Denes");
			for (int i = 0; i < newDenes.length(); i++) {
				if (deneName.equals(newDenes.getJSONObject(i).optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE))) return;
			}
			JSONArray liveDenes = liveChain.getJSONArray("Denes");
			for (int i = 0; i < liveDenes.length(); i++) {
				JSONObject dene = liveDenes.getJSONObject(i);
				if (deneName.equals(dene.optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE))) {
					newDenes.put(new JSONObject(dene.toString()));
					return;
				}
			}
		} catch (JSONException e) {
			logger.warn("could not carry over " + deneName + " for " + telepathonName + ": " + Utils.getStringException(e));
		}
	}

	// carryOverDene for every live Dene whose name starts with prefix (the per-sensor "Sensor <model> <address>" Denes)
	private void carryOverDenesStartingWith(String telepathonName, JSONObject telepathon, String prefix) {
		try {
			JSONObject liveChain = aDenomeManager.getTelepathonDeneChain(telepathonName);
			if (liveChain == null || !liveChain.has("Denes")) return;
			JSONArray liveDenes = liveChain.getJSONArray("Denes");
			for (int i = 0; i < liveDenes.length(); i++) {
				String name = liveDenes.getJSONObject(i).optString(TeleonomeConstants.DENE_NAME_ATTRIBUTE);
				if (name.startsWith(prefix)) carryOverDene(telepathonName, telepathon, name);
			}
		} catch (JSONException e) {
			logger.warn("could not carry over " + prefix + "* for " + telepathonName + ": " + Utils.getStringException(e));
		}
	}

	private static long deneWordLong(JSONObject dene, String deneWordName, long defaultValue) {
		JSONArray words = dene.optJSONArray("DeneWords");
		if (words == null) return defaultValue;
		for (int i = 0; i < words.length(); i++) {
			JSONObject word = words.optJSONObject(i);
			if (word != null && deneWordName.equals(word.optString("Name"))) {
				try {
					return Long.parseLong(word.get("Value").toString().trim());
				} catch (NumberFormatException | JSONException e) {
					return defaultValue;
				}
			}
		}
		return defaultValue;
	}
}
