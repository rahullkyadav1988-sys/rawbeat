import Foundation
import CoreBluetooth

final class RawBeatCore: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {

    enum DiagnosticMode {
        case readOnly
        case heartRateTest
        case passiveProprietary
        case liveHRTest
        case record
        case historyTest
    }

    private enum ConnectionState: String {
        case idle = "IDLE"
        case scanning = "SCANNING"
        case connecting = "CONNECTING"
        case connected = "CONNECTED"
        case discoveringServices = "DISCOVERING_SERVICES"
        case discoveringCharacteristics = "DISCOVERING_CHARACTERISTICS"
        case readingCharacteristics = "READING_CHARACTERISTICS"
        case subscribingHeartRate = "SUBSCRIBING_HEART_RATE"
        case collectingHeartRate = "COLLECTING_HEART_RATE"
        case unsubscribingHeartRate = "UNSUBSCRIBING_HEART_RATE"
        case subscribingProprietary = "SUBSCRIBING_PROPRIETARY"
        case collectingProprietary = "COLLECTING_PROPRIETARY"
        case readingFinalBattery = "READING_FINAL_BATTERY"
        case sendingLiveHROff = "SENDING_LIVE_HR_OFF"
        case waitingAfterLiveHROff = "WAITING_AFTER_LIVE_HR_OFF"
        case unsubscribingProprietary = "UNSUBSCRIBING_PROPRIETARY"
        case disconnecting = "DISCONNECTING"
        case disconnected = "DISCONNECTED"
        case completed = "COMPLETED"
        case failed = "FAILED"
    }

    private enum ReadOutcome {
        case success(String)
        case error(String)
        case timeout
        case notFound
        case notReadable(UInt)
        case skippedDisconnected
    }

    private enum NotificationOutcome {
        case enabled
        case disabledByPeripheral
        case error(String)
        case timeout
        case notFound
        case notNotifiable(UInt)
        case notConnected
        case skippedDisconnected
    }

    private struct ProprietaryChannelStats {
        let uuid: CBUUID
        var propertiesRaw: UInt?
        var propertiesText: String
        var isTarget: Bool
        var notifyEnabled: Bool = false
        var errorDomain: String?
        var errorCode: Int?
        var errorMessage: String?
        var statusNote: String = "NOT_RUN"
        var packetCount: Int = 0
        var totalBytes: Int = 0
        var updateErrors: Int = 0
    }

    private struct HeartRateMeasurement {
        let timestamp: String
        let bpm: Int
        let is16Bit: Bool
        let sensorContact: String
        let energyExpendedKJ: UInt16?
        let rrIntervalsRaw: [UInt16]
        let rrIntervalsMs: [Double]
        let rawHex: String
        let warning: String?
    }

    private static let proprietaryServiceUUID = CBUUID(string: "61080001-8D6D-82B8-614A-1C8CB0F8DCC6")
    private static let proprietaryCmdToStrapUUID = CBUUID(string: "61080002-8D6D-82B8-614A-1C8CB0F8DCC6")
    private static let proprietaryTargetUUIDs: [CBUUID] = [
        CBUUID(string: "61080003-8D6D-82B8-614A-1C8CB0F8DCC6"),
        CBUUID(string: "61080004-8D6D-82B8-614A-1C8CB0F8DCC6"),
        CBUUID(string: "61080005-8D6D-82B8-614A-1C8CB0F8DCC6")
    ]
    private static let heartRateServiceUUID = CBUUID(string: "180D")
    private static let heartRateMeasurementUUID = CBUUID(string: "2A37")
    private static let manufacturerNameUUID = CBUUID(string: "2A29")
    private static let batteryLevelUUID = CBUUID(string: "2A19")
    private static let targetReadUUIDs: [CBUUID] = [manufacturerNameUUID, batteryLevelUUID]

    private static let scanTimeoutInterval: TimeInterval = 20
    private static let connectTimeoutInterval: TimeInterval = 15
    private static let readTimeoutInterval: TimeInterval = 10
    private static let notifyStateTimeoutInterval: TimeInterval = 10
    private static let heartRateCollectionDuration: TimeInterval = 60
    private static let passiveCollectionDuration: TimeInterval = 90
    private static let liveHRCollectionDuration: TimeInterval = 45
    private static let historyCollectionDuration: TimeInterval = 60
    private static let historyIdleStopDuration: TimeInterval = 15
    private static let liveHRRetryDelay: TimeInterval = 4.0
    private static let liveHRStopWaitDuration: TimeInterval = 1.0
    private static let unsubscribeTimeoutInterval: TimeInterval = 3
    private static let disconnectTimeoutInterval: TimeInterval = 3
    private static let overallTimeoutInterval: TimeInterval = 150

    private let mode: DiagnosticMode
    private let recordDurationSeconds: TimeInterval?
    private var central: CBCentralManager!
    private var target: CBPeripheral?
    private var state: ConnectionState = .idle
    private var discoveredDeviceName: String?
    private var manufacturerName: String?
    private var batteryStart: Int?
    private var batteryEnd: Int?

    private var reconnectTimer: Timer?
    private var reconnectAttempt = 0
    private var isShuttingDown = false
    private var scanTimer: Timer?
    private var connectTimer: Timer?
    private var readTimer: Timer?
    private var finalBatteryTimer: Timer?
    private var notifyStateTimer: Timer?
    private var collectionTimer: Timer?
    private var unsubscribeTimer: Timer?
    private var disconnectTimer: Timer?
    private var overallTimer: Timer?

    private var pendingServiceDiscoveries: Set<CBUUID> = []
    private var targetCharacteristics: [CBUUID: CBCharacteristic] = [:]
    private var heartRateCharacteristic: CBCharacteristic?
    private var proprietaryCharacteristics: [CBUUID: CBCharacteristic] = [:]
    private var proprietaryOrderedUUIDs: [CBUUID] = []
    private var proprietaryStats: [CBUUID: ProprietaryChannelStats] = [:]
    private var pendingProprietarySubscribes: Set<CBUUID> = []
    private var pendingProprietaryUnsubscribes: Set<CBUUID> = []
    private var activeProprietaryNotifyChars: [CBCharacteristic] = []
    private var captureFilePath: String?
    private var captureFileHandle: FileHandle?
    private var sigintSource: DispatchSourceSignal?
    private var sigtermSource: DispatchSourceSignal?

    private var liveHRRetryTimer: Timer?
    private var liveHRStopWaitTimer: Timer?
    private var liveHROnAttemptCount = 0
    private var liveHROnFrameHex: String?
    private var liveHROffFrameHex: String?
    private var liveHROnWriteStatus: String = "NOT_SENT"
    private var liveHROffWriteStatus: String = "NOT_SENT"
    private var pendingWriteLabel: String?
    private var commandResponseCount = 0
    private var realtimeDataCount = 0

    private var historyIdleTimer: Timer?
    private var historyCmdFrameHex: String?
    private var historyCmdWriteStatus: String = "NOT_SENT"
    private var historyCmdAttemptCount = 0
    private var historySawTriggerFrame = false
    private var historyPacketCount = 0
    private var historyPacketTypeCounts: [String: Int] = [:]
    private var historyCRCValidCount = 0
    private var historyCRCInvalidCount = 0
    private var historicalBatchBuffer: [HistoricalSample] = []
    private var historicalSyncedCount = 0
    private var historicalBatchCount = 0
    private var lastSyncEpoch: Int64 = 0
    private var rtcStatus: String = "UNKNOWN"
    private var rtcCheckSent = false
    private var historyDrainActive = false
    private var historyPendingTrimPointer: UInt32?

    private var pulseDB: PulseDatabase?
    private var activeSessionId: Int64?
    private var hrvCalculator = HRVCalculator()
    private var savedSampleCount = 0
    private var savedRawPacketCount = 0
    private var crcValidPacketCount = 0
    private var crcInvalidPacketCount = 0
    private var lastHRVMetrics: HRVMetrics?
    private var recordStopInProgress = false
    private let timeOnlyFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "HH:mm:ss'Z'"
        return formatter
    }()

    private var readQueue: [CBCharacteristic] = []
    private var activeReadCharacteristic: CBCharacteristic?
    private var readResults: [CBUUID: ReadOutcome] = [:]
    private var hrNotificationOutcome: NotificationOutcome?
    private var hrMeasurements: [HeartRateMeasurement] = []
    private var hrDecodeErrors = 0
    private var didFinishDiagnostic = false
    private let isoFormatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter
    }()

    init(mode: DiagnosticMode, recordDurationSeconds: TimeInterval? = nil) {
        self.mode = mode
        self.recordDurationSeconds = recordDurationSeconds
        super.init()
        setupSignalHandlers()
        central = CBCentralManager(delegate: self, queue: .main)

        if mode == .record {
            if let duration = recordDurationSeconds {
                let safety = max(Self.overallTimeoutInterval, duration + 60)
                overallTimer = Timer.scheduledTimer(
                    withTimeInterval: safety,
                    repeats: false
                ) { [weak self] _ in
                    self?.handleOverallTimeout()
                }
            }
        } else {
            overallTimer = Timer.scheduledTimer(
                withTimeInterval: Self.overallTimeoutInterval,
                repeats: false
            ) { [weak self] _ in
                self?.handleOverallTimeout()
            }
        }
    }

    private func setupSignalHandlers() {
        signal(SIGINT, SIG_IGN)
        signal(SIGTERM, SIG_IGN)

        let intSource = DispatchSource.makeSignalSource(signal: SIGINT, queue: .main)
        intSource.setEventHandler { [weak self] in
            self?.handleShutdownSignal(name: "SIGINT")
        }
        intSource.resume()
        sigintSource = intSource

        let termSource = DispatchSource.makeSignalSource(signal: SIGTERM, queue: .main)
        termSource.setEventHandler { [weak self] in
            self?.handleShutdownSignal(name: "SIGTERM")
        }
        termSource.resume()
        sigtermSource = termSource
    }

    private func handleShutdownSignal(name: String) {
        guard !didFinishDiagnostic else { return }
        isShuttingDown = true
        reconnectTimer?.invalidate()
        reconnectTimer = nil
        log("\n[SIGNAL] Received \(name). Cleaning up...")
        if state == .collectingProprietary, let peripheral = target {
            if mode == .record {
                beginRecordShutdown(on: peripheral)
            } else if mode == .liveHRTest {
                sendLiveHROffAndFinish(on: peripheral)
            } else {
                unsubscribeProprietaryAndFinish(on: peripheral)
            }
        } else if state == .collectingHeartRate, let peripheral = target, let hrChar = heartRateCharacteristic {
            unsubscribeAndFinish(on: peripheral, characteristic: hrChar)
        } else {
            finalizeSessionIfOpen()
            printSummary()
            disconnectAndFinish()
        }
    }

    private func log(_ message: String) {
        print(message)
        fflush(stdout)
    }

    private func setState(_ newState: ConnectionState) {
        state = newState
        log("[STATE] \(newState.rawValue)")
    }

    private func centralStateDescription(_ state: CBManagerState) -> String {
        switch state {
        case .unknown: return "unknown"
        case .resetting: return "resetting"
        case .unsupported: return "unsupported"
        case .unauthorized: return "unauthorized"
        case .poweredOff: return "poweredOff"
        case .poweredOn: return "poweredOn"
        @unknown default: return "unknown(\(state.rawValue))"
        }
    }

    private func formatError(_ error: Error) -> String {
        let nsError = error as NSError
        return "\(nsError.localizedDescription) (domain: \(nsError.domain), code: \(nsError.code))"
    }

    private func formatHex(_ data: Data) -> String {
        data.map { String(format: "%02X", $0) }.joined(separator: " ")
    }

    private func characteristicLabel(_ uuid: CBUUID) -> String {
        switch uuid {
        case Self.manufacturerNameUUID:
            return "2A29 (Manufacturer Name)"
        case Self.batteryLevelUUID:
            return "2A19 (Battery Level)"
        default:
            return uuid.uuidString
        }
    }

    private func propertiesDescription(_ props: CBCharacteristicProperties) -> String {
        var names: [String] = []
        if props.contains(.broadcast) { names.append("broadcast") }
        if props.contains(.read) { names.append("read") }
        if props.contains(.writeWithoutResponse) { names.append("writeWithoutResponse") }
        if props.contains(.write) { names.append("write") }
        if props.contains(.notify) { names.append("notify") }
        if props.contains(.indicate) { names.append("indicate") }
        if props.contains(.authenticatedSignedWrites) { names.append("authenticatedSignedWrites") }
        if props.contains(.extendedProperties) { names.append("extendedProperties") }
        return names.isEmpty ? "none" : names.joined(separator: ", ")
    }

    private func shortProprietaryUUID(_ uuid: CBUUID) -> String {
        let s = uuid.uuidString
        if s.hasPrefix("6108") && s.count >= 8 {
            let start = s.index(s.startIndex, offsetBy: 4)
            let end = s.index(s.startIndex, offsetBy: 8)
            return String(s[start..<end])
        }
        return s
    }

    private func buildWhoopFrame(payload: [UInt8]) -> (data: Data, length: UInt16, crc8: UInt8, crc32: UInt32) {
        return FrameCodec.buildCommandFrame(payload: payload)
    }

    private func finalizeSessionIfOpen() {
        guard let db = pulseDB, let sessionId = activeSessionId else { return }
        let endedAt = isoFormatter.string(from: Date())
        db.updateSessionEnd(sessionId: sessionId, endedAtUTC: endedAt, batteryEnd: batteryEnd)
        activeSessionId = nil
    }

    private func invalidateAllTimers() {
        reconnectTimer?.invalidate()
        reconnectTimer = nil
        scanTimer?.invalidate()
        scanTimer = nil
        connectTimer?.invalidate()
        connectTimer = nil
        readTimer?.invalidate()
        readTimer = nil
        finalBatteryTimer?.invalidate()
        finalBatteryTimer = nil
        notifyStateTimer?.invalidate()
        notifyStateTimer = nil
        collectionTimer?.invalidate()
        collectionTimer = nil
        historyIdleTimer?.invalidate()
        historyIdleTimer = nil
        liveHRRetryTimer?.invalidate()
        liveHRRetryTimer = nil
        liveHRStopWaitTimer?.invalidate()
        liveHRStopWaitTimer = nil
        unsubscribeTimer?.invalidate()
        unsubscribeTimer = nil
        disconnectTimer?.invalidate()
        disconnectTimer = nil
        overallTimer?.invalidate()
        overallTimer = nil
    }

    private func handleOverallTimeout() {
        guard !didFinishDiagnostic else { return }
        log("\n[TIMEOUT] Overall diagnostic timeout (\(Int(Self.overallTimeoutInterval))s) reached in state \(state.rawValue).")
        for uuid in Self.targetReadUUIDs where readResults[uuid] == nil {
            readResults[uuid] = .timeout
        }
        if mode == .heartRateTest && hrNotificationOutcome == nil {
            hrNotificationOutcome = .timeout
        }
        if mode == .passiveProprietary || mode == .liveHRTest || mode == .record || mode == .historyTest {
            for uuid in pendingProprietarySubscribes {
                proprietaryStats[uuid]?.statusNote = "TIMEOUT"
            }
        }
        printSummary()
        finish(exitCode: 2)
    }

    private func closeCaptureFile() {
        if let handle = captureFileHandle {
            do {
                try handle.synchronize()
                try handle.close()
            } catch {
                log("[CAPTURE][WARN] Failed closing capture file: \(formatError(error))")
            }
            captureFileHandle = nil
        }
    }

    private func openCaptureFile() -> Bool {
        let fileManager = FileManager.default
        let capturesDir = (fileManager.currentDirectoryPath as NSString).appendingPathComponent("captures")
        do {
            try fileManager.createDirectory(atPath: capturesDir, withIntermediateDirectories: true, attributes: nil)
        } catch {
            log("[CAPTURE][ERROR] Could not create captures directory (\(capturesDir)): \(formatError(error))")
            return false
        }

        let stampFormatter = DateFormatter()
        stampFormatter.locale = Locale(identifier: "en_US_POSIX")
        stampFormatter.timeZone = TimeZone(secondsFromGMT: 0)
        stampFormatter.dateFormat = "yyyyMMdd'T'HHmmss'Z'"
        let prefix: String
        switch mode {
        case .liveHRTest: prefix = "whoop_live_hr_"
        case .historyTest: prefix = "whoop_history_test_"
        default: prefix = "whoop_passive_"
        }
        let fileName = "\(prefix)\(stampFormatter.string(from: Date())).jsonl"
        let fullPath = (capturesDir as NSString).appendingPathComponent(fileName)

        guard fileManager.createFile(atPath: fullPath, contents: nil, attributes: nil) else {
            log("[CAPTURE][ERROR] Could not create capture file: \(fullPath)")
            return false
        }

        do {
            let handle = try FileHandle(forWritingTo: URL(fileURLWithPath: fullPath))
            captureFileHandle = handle
            captureFilePath = fullPath
            log("[CAPTURE] Writing JSONL frames to: \(fullPath)")
            return true
        } catch {
            log("[CAPTURE][ERROR] Could not open capture file for writing: \(formatError(error))")
            return false
        }
    }

    private func appendHistoryJSONL(timestamp: String, uuid: String, length: Int, packetType: UInt8?, crcValid: Bool, hex: String) {
        guard let handle = captureFileHandle else { return }
        let escapedTimestamp = timestamp.replacingOccurrences(of: "\"", with: "\\\"")
        let escapedUUID = uuid.replacingOccurrences(of: "\"", with: "\\\"")
        let typeJSON = packetType.map { String(format: "\"0x%02X\"", $0) } ?? "null"
        let line = "{\"timestamp\":\"\(escapedTimestamp)\",\"uuid\":\"\(escapedUUID)\",\"length\":\(length),\"packetType\":\(typeJSON),\"crcValid\":\(crcValid ? "true" : "false"),\"hex\":\"\(hex)\"}\n"
        guard let data = line.data(using: .utf8) else { return }
        do {
            try handle.write(contentsOf: data)
            try handle.synchronize()
        } catch {
            log("[CAPTURE][WARN] Failed writing history JSONL record: \(formatError(error))")
        }
    }

    private func appendJSONL(timestamp: String, uuid: String, length: Int, hex: String) {
        guard let handle = captureFileHandle else { return }
        let escapedTimestamp = timestamp.replacingOccurrences(of: "\"", with: "\\\"")
        let escapedUUID = uuid.replacingOccurrences(of: "\"", with: "\\\"")
        let line = "{\"timestamp\":\"\(escapedTimestamp)\",\"uuid\":\"\(escapedUUID)\",\"length\":\(length),\"hex\":\"\(hex)\"}\n"
        guard let data = line.data(using: .utf8) else { return }
        do {
            try handle.write(contentsOf: data)
            try handle.synchronize()
        } catch {
            log("[CAPTURE][WARN] Failed writing JSONL record: \(formatError(error))")
        }
    }

    private func finish(exitCode: Int32) {
        guard !didFinishDiagnostic else { return }
        didFinishDiagnostic = true
        invalidateAllTimers()
        finalizeSessionIfOpen()
        pulseDB?.close()
        pulseDB = nil
        closeCaptureFile()
        sigintSource?.cancel()
        sigtermSource?.cancel()
        if central.isScanning {
            central.stopScan()
        }
        exit(exitCode)
    }

    private func scheduleRecordReconnect(reason: String) {
        guard mode == .record, !isShuttingDown, !didFinishDiagnostic else { return }
        reconnectTimer?.invalidate()
        scanTimer?.invalidate()
        scanTimer = nil
        connectTimer?.invalidate()
        connectTimer = nil
        readTimer?.invalidate()
        readTimer = nil
        notifyStateTimer?.invalidate()
        notifyStateTimer = nil
        collectionTimer?.invalidate()
        collectionTimer = nil
        historyIdleTimer?.invalidate()
        historyIdleTimer = nil
        target = nil
        pendingServiceDiscoveries.removeAll()
        targetCharacteristics.removeAll()
        proprietaryCharacteristics.removeAll()
        activeProprietaryNotifyChars.removeAll()
        pendingProprietarySubscribes.removeAll()
        pendingProprietaryUnsubscribes.removeAll()

        reconnectAttempt += 1
        let delay = min(60.0, 2.0 * pow(2.0, Double(min(reconnectAttempt - 1, 5))))
        log(String(format: "[RECONNECT] Attempt #%d in %.0fs (reason: %@)", reconnectAttempt, delay, reason))
        setState(.idle)
        updateSyncState(isSyncing: false, logLine: "Reconnecting in \(Int(delay))s (\(reason))")

        reconnectTimer = Timer.scheduledTimer(withTimeInterval: delay, repeats: false) { [weak self] _ in
            guard let self = self, !self.isShuttingDown, !self.didFinishDiagnostic else { return }
            self.reconnectTimer = nil
            guard self.central.state == .poweredOn else {
                self.log("[RECONNECT] Bluetooth not poweredOn yet; waiting for centralManagerDidUpdateState.")
                return
            }
            self.startScanning()
        }
    }

    private func startScanning() {
        setState(.scanning)
        log("Scanning for WHOOP...")
        central.scanForPeripherals(withServices: nil, options: nil)

        scanTimer?.invalidate()
        scanTimer = Timer.scheduledTimer(
            withTimeInterval: Self.scanTimeoutInterval,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, self.state == .scanning else { return }
            self.central.stopScan()
            if self.mode == .record && !self.isShuttingDown {
                self.log("[TIMEOUT] Scan timeout (\(Int(Self.scanTimeoutInterval))s). Scheduling auto-reconnect...")
                self.scheduleRecordReconnect(reason: "scan_timeout")
                return
            }
            self.log("[TIMEOUT] Scan timeout (\(Int(Self.scanTimeoutInterval))s): no WHOOP peripheral discovered.")
            self.setState(.failed)
            self.finish(exitCode: 2)
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        log("[BT] Central state: \(centralStateDescription(central.state)) (\(central.state.rawValue))")

        guard central.state == .poweredOn else {
            if central.state == .unauthorized || central.state == .unsupported {
                log("Bluetooth not ready: \(centralStateDescription(central.state))")
                setState(.failed)
                finish(exitCode: 1)
            } else if central.state == .poweredOff && mode == .record && !isShuttingDown {
                log("[BT] Bluetooth powered off; waiting for power-on to auto-reconnect.")
                scanTimer?.invalidate()
                connectTimer?.invalidate()
                setState(.disconnected)
                updateSyncState(isSyncing: false, logLine: "Bluetooth off — waiting")
            } else if central.state == .poweredOff {
                log("Bluetooth not ready: \(centralStateDescription(central.state))")
                setState(.failed)
                finish(exitCode: 1)
            }
            return
        }

        if mode == .record && (state == .disconnected || state == .idle) && !isShuttingDown {
            reconnectTimer?.invalidate()
            reconnectTimer = nil
            startScanning()
            return
        }

        guard state == .idle else { return }
        startScanning()
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let name = (
            advertisementData[CBAdvertisementDataLocalNameKey] as? String
            ?? peripheral.name ?? ""
        ).trimmingCharacters(in: .whitespacesAndNewlines)

        guard name.uppercased().contains("WHOOP"),
              target == nil else { return }

        scanTimer?.invalidate()
        scanTimer = nil

        target = peripheral
        discoveredDeviceName = name
        central.stopScan()

        log("WHOOP found. Attempting connection...")
        log("Name: \(name)")
        log("Signal: \(RSSI) dBm")

        setState(.connecting)
        peripheral.delegate = self
        central.connect(peripheral, options: nil)

        connectTimer = Timer.scheduledTimer(
            withTimeInterval: Self.connectTimeoutInterval,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, self.state == .connecting else { return }
            self.central.cancelPeripheralConnection(peripheral)
            if self.mode == .record && !self.isShuttingDown {
                self.log("[TIMEOUT] Connection timeout (\(Int(Self.connectTimeoutInterval))s). Scheduling auto-reconnect...")
                self.scheduleRecordReconnect(reason: "connect_timeout")
                return
            }
            self.log("[TIMEOUT] Connection timeout (\(Int(Self.connectTimeoutInterval))s).")
            self.setState(.failed)
            self.finish(exitCode: 2)
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didConnect peripheral: CBPeripheral
    ) {
        connectTimer?.invalidate()
        connectTimer = nil
        reconnectTimer?.invalidate()
        reconnectTimer = nil
        reconnectAttempt = 0

        setState(.connected)
        log("\nCONNECTION SUCCESSFUL")
        setState(.discoveringServices)
        log("Discovering GATT services...")
        peripheral.discoverServices(nil)
    }

    func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        connectTimer?.invalidate()
        connectTimer = nil

        let detail = error.map(formatError) ?? "Unknown error"
        log("Connection failed: \(detail)")
        if mode == .record && !isShuttingDown {
            scheduleRecordReconnect(reason: "didFailToConnect")
            return
        }
        setState(.failed)
        finish(exitCode: 1)
    }

    func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        readTimer?.invalidate()
        readTimer = nil
        notifyStateTimer?.invalidate()
        notifyStateTimer = nil
        collectionTimer?.invalidate()
        collectionTimer = nil
        unsubscribeTimer?.invalidate()
        unsubscribeTimer = nil
        disconnectTimer?.invalidate()
        disconnectTimer = nil

        if let error = error {
            log("Disconnected with error: \(formatError(error))")
        } else {
            log("Disconnected: Normal disconnect")
        }

        if state == .disconnecting {
            setState(.completed)
            finish(exitCode: 0)
            return
        }

        setState(.disconnected)
        for uuid in Self.targetReadUUIDs where readResults[uuid] == nil {
            readResults[uuid] = .skippedDisconnected
        }
        if mode == .heartRateTest && hrNotificationOutcome == nil {
            hrNotificationOutcome = .skippedDisconnected
        }
        if mode == .passiveProprietary || mode == .liveHRTest || mode == .record || mode == .historyTest {
            for uuid in pendingProprietarySubscribes {
                proprietaryStats[uuid]?.statusNote = "SKIPPED_DISCONNECTED"
            }
            pendingProprietarySubscribes.removeAll()
        }
        historyIdleTimer?.invalidate()
        historyIdleTimer = nil
        finalBatteryTimer?.invalidate()
        finalBatteryTimer = nil
        liveHRRetryTimer?.invalidate()
        liveHRRetryTimer = nil
        liveHRStopWaitTimer?.invalidate()
        liveHRStopWaitTimer = nil
        finalizeSessionIfOpen()
        if mode == .record && !isShuttingDown {
            scheduleRecordReconnect(reason: error?.localizedDescription ?? "unexpected_disconnect")
            return
        }
        printSummary()
        finish(exitCode: error == nil ? 0 : 1)
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverServices error: Error?
    ) {
        if let error = error {
            log("Service discovery error: \(formatError(error))")
            setState(.failed)
            disconnectAndFinish()
            return
        }

        guard let services = peripheral.services, !services.isEmpty else {
            log("No services returned.")
            setState(.failed)
            disconnectAndFinish()
            return
        }

        log("\nGATT SERVICES: \(services.count)")
        setState(.discoveringCharacteristics)
        pendingServiceDiscoveries = Set(services.map { $0.uuid })

        for service in services {
            log("\nSERVICE: \(service.uuid.uuidString)")
            peripheral.discoverCharacteristics(nil, for: service)
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        pendingServiceDiscoveries.remove(service.uuid)

        if let error = error {
            log("Characteristic discovery error for \(service.uuid.uuidString): \(formatError(error))")
        } else {
            log("\nCHARACTERISTICS FOR: \(service.uuid.uuidString)")
            for characteristic in service.characteristics ?? [] {
                log("UUID: \(characteristic.uuid.uuidString)")
                log("Properties: \(characteristic.properties.rawValue) (\(propertiesDescription(characteristic.properties)))")

                if Self.targetReadUUIDs.contains(characteristic.uuid) {
                    targetCharacteristics[characteristic.uuid] = characteristic
                }
                if service.uuid == Self.heartRateServiceUUID && characteristic.uuid == Self.heartRateMeasurementUUID {
                    heartRateCharacteristic = characteristic
                }
                if service.uuid == Self.proprietaryServiceUUID {
                    proprietaryCharacteristics[characteristic.uuid] = characteristic
                    if !proprietaryOrderedUUIDs.contains(characteristic.uuid) {
                        proprietaryOrderedUUIDs.append(characteristic.uuid)
                    }
                    let isTarget = Self.proprietaryTargetUUIDs.contains(characteristic.uuid)
                    proprietaryStats[characteristic.uuid] = ProprietaryChannelStats(
                        uuid: characteristic.uuid,
                        propertiesRaw: characteristic.properties.rawValue,
                        propertiesText: propertiesDescription(characteristic.properties),
                        isTarget: isTarget,
                        statusNote: isTarget ? "PENDING_SUBSCRIBE" : "DISCOVERED_NOT_SUBSCRIBED"
                    )
                }
            }
        }

        if pendingServiceDiscoveries.isEmpty {
            beginReadOnlyTests(on: peripheral)
        }
    }

    private func beginReadOnlyTests(on peripheral: CBPeripheral) {
        log("\n================================")
        log("READ-ONLY CHARACTERISTIC TESTS")
        log("Targets: 2A29, 2A19")
        log("No writes. No notifications.")
        log("================================")

        readQueue = []
        for uuid in Self.targetReadUUIDs {
            guard let characteristic = targetCharacteristics[uuid] else {
                log("[READ] \(characteristicLabel(uuid)): NOT FOUND")
                readResults[uuid] = .notFound
                continue
            }

            guard characteristic.properties.contains(.read) else {
                log("[READ] \(characteristicLabel(uuid)): NOT READABLE (properties: \(characteristic.properties.rawValue))")
                readResults[uuid] = .notReadable(characteristic.properties.rawValue)
                continue
            }

            readQueue.append(characteristic)
        }

        if readQueue.isEmpty {
            proceedAfterReadOnlyTests(on: peripheral)
            return
        }

        setState(.readingCharacteristics)
        issueNextRead(on: peripheral)
    }

    private func proceedAfterReadOnlyTests(on peripheral: CBPeripheral) {
        switch mode {
        case .readOnly:
            printSummary()
            disconnectAndFinish()
        case .heartRateTest:
            beginHeartRateNotificationTest(on: peripheral)
        case .passiveProprietary, .liveHRTest, .record, .historyTest:
            beginPassiveProprietaryListener(on: peripheral)
        }
    }

    private func issueNextRead(on peripheral: CBPeripheral) {
        readTimer?.invalidate()
        readTimer = nil
        activeReadCharacteristic = nil

        guard peripheral.state == .connected else {
            log("[READ] Peripheral no longer connected (CBPeripheralState: \(peripheral.state.rawValue)).")
            for characteristic in readQueue where readResults[characteristic.uuid] == nil {
                readResults[characteristic.uuid] = .skippedDisconnected
            }
            readQueue.removeAll()
            if mode == .heartRateTest && hrNotificationOutcome == nil {
                hrNotificationOutcome = .notConnected
            }
            printSummary()
            setState(.disconnected)
            finish(exitCode: 1)
            return
        }

        guard !readQueue.isEmpty else {
            proceedAfterReadOnlyTests(on: peripheral)
            return
        }

        let characteristic = readQueue.removeFirst()
        activeReadCharacteristic = characteristic
        log("\n[READ] Requesting \(characteristicLabel(characteristic.uuid))...")

        readTimer = Timer.scheduledTimer(
            withTimeInterval: Self.readTimeoutInterval,
            repeats: false
        ) { [weak self] _ in
            guard let self = self,
                  let active = self.activeReadCharacteristic,
                  active.uuid == characteristic.uuid else { return }
            self.log("[TIMEOUT] Read timeout (\(Int(Self.readTimeoutInterval))s) for \(self.characteristicLabel(active.uuid)).")
            self.readResults[active.uuid] = .timeout
            self.activeReadCharacteristic = nil
            self.issueNextRead(on: peripheral)
        }

        // Strictly read-only request: no writeValue, no setNotifyValue.
        peripheral.readValue(for: characteristic)
    }

    private func beginHeartRateNotificationTest(on peripheral: CBPeripheral) {
        log("\n================================")
        log("HEART RATE NOTIFICATION TEST")
        log("Service: 180D / Characteristic: 2A37")
        log("Max collection window: \(Int(Self.heartRateCollectionDuration))s")
        log("No writes. No proprietary subscriptions.")
        log("================================")

        guard peripheral.state == .connected else {
            log("[HR] Peripheral is not connected (CBPeripheralState: \(peripheral.state.rawValue)). Aborting subscription.")
            hrNotificationOutcome = .notConnected
            printSummary()
            setState(.disconnected)
            finish(exitCode: 1)
            return
        }

        guard let characteristic = heartRateCharacteristic else {
            log("[HR] Characteristic 180D / 2A37 NOT FOUND.")
            hrNotificationOutcome = .notFound
            printSummary()
            disconnectAndFinish()
            return
        }

        guard characteristic.properties.contains(.notify) else {
            log("[HR] Characteristic 2A37 does NOT advertise .notify (properties: \(characteristic.properties.rawValue) [\(propertiesDescription(characteristic.properties))]).")
            hrNotificationOutcome = .notNotifiable(characteristic.properties.rawValue)
            printSummary()
            disconnectAndFinish()
            return
        }

        log("[HR] Peripheral connected. 180D / 2A37 advertises .notify (properties: \(characteristic.properties.rawValue) [\(propertiesDescription(characteristic.properties))]).")
        setState(.subscribingHeartRate)
        log("[HR] Subscribing via setNotifyValue(true, for: 2A37)...")

        notifyStateTimer = Timer.scheduledTimer(
            withTimeInterval: Self.notifyStateTimeoutInterval,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, self.state == .subscribingHeartRate else { return }
            self.log("[TIMEOUT] Notification state update timeout (\(Int(Self.notifyStateTimeoutInterval))s) for 2A37.")
            self.hrNotificationOutcome = .timeout
            self.printSummary()
            self.disconnectAndFinish()
        }

        peripheral.setNotifyValue(true, for: characteristic)
    }

    private func beginPassiveProprietaryListener(on peripheral: CBPeripheral) {
        let isLiveHR = (mode == .liveHRTest || mode == .record)
        let isRecord = (mode == .record)
        let windowSeconds = Int(isLiveHR ? Self.liveHRCollectionDuration : Self.passiveCollectionDuration)

        log("\n================================")
        if mode == .historyTest {
            log("HISTORICAL DATA TEST (SEND_HISTORICAL_DATA, ZERO TRIM)")
            log("Service: \(Self.proprietaryServiceUUID.uuidString)")
            log("Max listen window: \(Int(Self.historyCollectionDuration))s (or \(Int(Self.historyIdleStopDuration))s idle after first 0x2F/0x24)")
            log("ONLY sends cmd=0x16 (params=[0x00]). NO 0x17 ACK/trim, NO SQLite writes.")
        } else if isRecord {
            let durationText = recordDurationSeconds.map { "\(Int($0))s" } ?? "continuous (Ctrl+C to stop)"
            log("RAWBEAT LOCAL RECORD ENGINE [--record]")
            log("Service: \(Self.proprietaryServiceUUID.uuidString)")
            log("Duration: \(durationText)")
            log("SQLite WAL: data/naivo_pulse.sqlite | No 0x17/0x16 commands.")
        } else if isLiveHR {
            log("LIVE HR STREAM TEST (TOGGLE_REALTIME_HR)")
            log("Service: \(Self.proprietaryServiceUUID.uuidString)")
            log("Max capture window: \(windowSeconds)s")
            log("Will ONLY send TOGGLE_REALTIME_HR ON/OFF (cmd=0x03). Leaving 61080007 unsubscribed.")
        } else {
            log("PASSIVE PROPRIETARY LISTENER (ZERO WRITES)")
            log("Service: \(Self.proprietaryServiceUUID.uuidString)")
            log("Max capture window: \(windowSeconds)s")
            log("Zero writes. No 2A37 subscription during passive capture.")
        }
        log("================================")

        guard peripheral.state == .connected else {
            log("[PASSIVE] Peripheral is not connected (CBPeripheralState: \(peripheral.state.rawValue)).")
            for uuid in Self.proprietaryTargetUUIDs {
                proprietaryStats[uuid] = ProprietaryChannelStats(
                    uuid: uuid,
                    propertiesRaw: nil,
                    propertiesText: "unknown",
                    isTarget: true,
                    statusNote: "SKIPPED_NOT_CONNECTED"
                )
            }
            printSummary()
            setState(.disconnected)
            finish(exitCode: 1)
            return
        }

        if proprietaryOrderedUUIDs.isEmpty {
            log("[PASSIVE] No characteristics discovered under \(Self.proprietaryServiceUUID.uuidString).")
            for uuid in Self.proprietaryTargetUUIDs {
                proprietaryStats[uuid] = ProprietaryChannelStats(
                    uuid: uuid,
                    propertiesRaw: nil,
                    propertiesText: "unknown",
                    isTarget: true,
                    statusNote: "NOT_FOUND"
                )
            }
            printSummary()
            disconnectAndFinish()
            return
        }

        log("\n[PASSIVE] All characteristics discovered under \(Self.proprietaryServiceUUID.uuidString):")
        for uuid in proprietaryOrderedUUIDs {
            if let char = proprietaryCharacteristics[uuid] {
                let roleTag = Self.proprietaryTargetUUIDs.contains(uuid) ? "[TARGET]" : "[OBSERVED ONLY]"
                log("  \(roleTag) \(uuid.uuidString) | properties=\(char.properties.rawValue) (\(propertiesDescription(char.properties)))")
            }
        }

        if mode == .record {
            let db = PulseDatabase(relativePath: "data/naivo_pulse.sqlite")
            do {
                try db.open()
                pulseDB = db
                let startedAt = isoFormatter.string(from: Date())
                let notes = recordDurationSeconds.map { "duration=\(Int($0))s" } ?? "continuous"
                if let sessionId = db.createSession(
                    startedAtUTC: startedAt,
                    deviceName: discoveredDeviceName,
                    manufacturer: manufacturerName,
                    batteryStart: batteryStart,
                    notes: notes
                ) {
                    activeSessionId = sessionId
                    log("[DB] Opened \(db.dbPath) (WAL mode) | session_id=\(sessionId)")
                } else {
                    log("[DB][ERROR] Failed to create session row.")
                    printSummary()
                    disconnectAndFinish()
                    return
                }
            } catch {
                log("[DB][ERROR] Failed to open SQLite database: \(formatError(error))")
                printSummary()
                disconnectAndFinish()
                return
            }
        } else {
            _ = openCaptureFile()
        }

        pendingProprietarySubscribes.removeAll()
        activeProprietaryNotifyChars.removeAll()

        var toSubscribe: [CBCharacteristic] = []
        for uuid in Self.proprietaryTargetUUIDs {
            guard let characteristic = proprietaryCharacteristics[uuid] else {
                log("[PASSIVE][WARN] Target \(uuid.uuidString) NOT FOUND.")
                proprietaryStats[uuid] = ProprietaryChannelStats(
                    uuid: uuid,
                    propertiesRaw: nil,
                    propertiesText: "not found",
                    isTarget: true,
                    statusNote: "NOT_FOUND"
                )
                continue
            }

            let canSubscribe = characteristic.properties.contains(.notify) || characteristic.properties.contains(.indicate)
            guard canSubscribe else {
                log("[PASSIVE][WARN] Target \(uuid.uuidString) does NOT advertise .notify or .indicate (properties=\(characteristic.properties.rawValue) [\(propertiesDescription(characteristic.properties))]).")
                proprietaryStats[uuid]?.statusNote = "NOT_NOTIFIABLE"
                continue
            }

            toSubscribe.append(characteristic)
            pendingProprietarySubscribes.insert(uuid)
        }

        if toSubscribe.isEmpty {
            log("[PASSIVE] No subscribable target characteristics available.")
            printSummary()
            disconnectAndFinish()
            return
        }

        setState(.subscribingProprietary)
        notifyStateTimer = Timer.scheduledTimer(
            withTimeInterval: Self.notifyStateTimeoutInterval,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, self.state == .subscribingProprietary else { return }
            self.log("[TIMEOUT] Subscription state timeout (\(Int(Self.notifyStateTimeoutInterval))s). Pending: \(self.pendingProprietarySubscribes.map { $0.uuidString }.sorted().joined(separator: ", "))")
            for uuid in self.pendingProprietarySubscribes {
                self.proprietaryStats[uuid]?.statusNote = "SUBSCRIBE_TIMEOUT"
            }
            self.pendingProprietarySubscribes.removeAll()
            self.startPassiveCollectionWindow(on: peripheral)
        }

        // Subscribe to 0003, 0004, 0005 first before any command is ever considered.
        for characteristic in toSubscribe {
            log("[PASSIVE] Subscribing via setNotifyValue(true, for: \(characteristic.uuid.uuidString))...")
            peripheral.setNotifyValue(true, for: characteristic)
        }
    }

    private func startPassiveCollectionWindow(on peripheral: CBPeripheral) {
        notifyStateTimer?.invalidate()
        notifyStateTimer = nil

        guard !activeProprietaryNotifyChars.isEmpty else {
            log("[PASSIVE] No proprietary notify channels were successfully enabled.")
            printSummary()
            disconnectAndFinish()
            return
        }

        if mode == .historyTest {
            let enabledUUIDs = Set(activeProprietaryNotifyChars.map { $0.uuid })
            guard Self.proprietaryTargetUUIDs.allSatisfy({ enabledUUIDs.contains($0) }) else {
                log("[HISTORY][ERROR] Not all required notify channels (0003, 0004, 0005) have isNotifying == true. Aborting write.")
                printSummary()
                unsubscribeProprietaryAndFinish(on: peripheral)
                return
            }

            guard let cmdChar = proprietaryCharacteristics[Self.proprietaryCmdToStrapUUID] else {
                log("[HISTORY][ERROR] Write characteristic \(Self.proprietaryCmdToStrapUUID.uuidString) not found.")
                historyCmdWriteStatus = "ERROR (characteristic 61080002 not found)"
                printSummary()
                unsubscribeProprietaryAndFinish(on: peripheral)
                return
            }

            setState(.collectingProprietary)
            historyCmdAttemptCount = 0
            log("\n[HISTORY] All 3 notify channels confirmed (isNotifying = true).")
            sendHistoryRequest(on: peripheral, cmdChar: cmdChar)
            return
        }

        if mode == .liveHRTest || mode == .record {
            let enabledUUIDs = Set(activeProprietaryNotifyChars.map { $0.uuid })
            guard Self.proprietaryTargetUUIDs.allSatisfy({ enabledUUIDs.contains($0) }) else {
                log("[LIVE_HR][ERROR] Not all required notify channels (0003, 0004, 0005) have isNotifying == true. Aborting write.")
                printSummary()
                unsubscribeProprietaryAndFinish(on: peripheral)
                return
            }

            guard let cmdChar = proprietaryCharacteristics[Self.proprietaryCmdToStrapUUID] else {
                log("[LIVE_HR][ERROR] Write characteristic \(Self.proprietaryCmdToStrapUUID.uuidString) not found.")
                liveHROnWriteStatus = "ERROR (characteristic 61080002 not found)"
                printSummary()
                unsubscribeProprietaryAndFinish(on: peripheral)
                return
            }

            setState(.collectingProprietary)
            liveHROnAttemptCount = 0
            log("\n[LIVE_HR] All 3 notify channels confirmed (isNotifying = true).")
            sendLiveHROn(on: peripheral, cmdChar: cmdChar)
            return
        }

        setState(.collectingProprietary)
        log("\n[PASSIVE] Listening passively on \(activeProprietaryNotifyChars.count) channel(s) for up to \(Int(Self.passiveCollectionDuration))s (zero writes)...")

        collectionTimer = Timer.scheduledTimer(
            withTimeInterval: Self.passiveCollectionDuration,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, self.state == .collectingProprietary else { return }
            self.log("\n[PASSIVE] Capture window (\(Int(Self.passiveCollectionDuration))s) complete.")
            self.unsubscribeProprietaryAndFinish(on: peripheral)
        }
    }

    private func sendHistoryRequest(on peripheral: CBPeripheral, cmdChar: CBCharacteristic) {
        guard peripheral.state == .connected else {
            log("[HISTORY][ERROR] Peripheral disconnected before SEND_HISTORICAL_DATA write.")
            historyCmdWriteStatus = "ERROR (disconnected before write)"
            printSummary()
            disconnectAndFinish()
            return
        }

        historyCmdAttemptCount += 1
        historyDrainActive = true
        let frame = FrameCodec.buildSendHistoricalDataCommand()
        let hex = FrameCodec.formatHex(frame.data)
        historyCmdFrameHex = hex
        let attemptLabel = historyCmdAttemptCount == 1 ? "attempt 1/2" : "retry attempt 2/2"
        log(String(format: "[HISTORY] Prepared SEND_HISTORICAL_DATA frame (%@, len=%d, lengthField=0x%04X, crc8=0x%02X, crc32=0x%08X):", attemptLabel, frame.data.count, frame.length, frame.crc8, frame.crc32))
        log("[HISTORY] TX 0x16 -> [\(hex)]")
        updateSyncState(isSyncing: true, logLine: "TX 0x16 SEND_HISTORICAL_DATA (\(attemptLabel))")
        pendingWriteLabel = "HISTORY"
        historyCmdWriteStatus = "PENDING_RESPONSE (\(attemptLabel))"
        peripheral.writeValue(frame.data, for: cmdChar, type: cmdChar.properties.contains(.write) ? .withResponse : .withoutResponse)
    }

    private func sendSetClock(on peripheral: CBPeripheral, cmdChar: CBCharacteristic, reason: String) {
        guard peripheral.state == .connected, !rtcCheckSent else { return }
        rtcCheckSent = true
        let nowEpoch = UInt32(max(0, Int64(Date().timeIntervalSince1970)))
        let frame = FrameCodec.buildSetClockCommand(unixEpochSeconds: nowEpoch)
        let hex = FrameCodec.formatHex(frame.data)
        rtcStatus = "SYNCING (\(reason))"
        log("[RTC] Strap clock invalid (\(reason)). Sending SET_CLOCK 0x0A -> epoch=\(nowEpoch) [\(hex)]")
        updateSyncState(isSyncing: historyDrainActive, logLine: "TX 0x0A SET_CLOCK epoch=\(nowEpoch)")
        pendingWriteLabel = "SET_CLOCK"
        peripheral.writeValue(frame.data, for: cmdChar, type: cmdChar.properties.contains(.write) ? .withResponse : .withoutResponse)
    }

    private func sendHistoricalTrimAck(on peripheral: CBPeripheral, cmdChar: CBCharacteristic, trimPointer: UInt32) {
        guard peripheral.state == .connected else { return }
        let frame = FrameCodec.buildHistoricalDataResultCommand(trimPointer: trimPointer)
        let hex = FrameCodec.formatHex(frame.data)
        log(String(format: "[HISTORY] Batch #%d committed. TX 0x17 HISTORICAL_DATA_RESULT trim=0x%08X -> [%@]", historicalBatchCount, trimPointer, hex))
        updateSyncState(isSyncing: true, logLine: String(format: "TX 0x17 ACK trim=0x%08X (batch #%d)", trimPointer, historicalBatchCount))
        pendingWriteLabel = "HISTORY_ACK"
        peripheral.writeValue(frame.data, for: cmdChar, type: cmdChar.properties.contains(.write) ? .withResponse : .withoutResponse)
    }

    private func updateSyncState(isSyncing: Bool, logLine: String) {
        let nowUTC = isoFormatter.string(from: Date())
        pulseDB?.updateSyncStatus(
            isSyncing: isSyncing,
            syncedCount: historicalSyncedCount,
            lastSyncEpoch: lastSyncEpoch,
            rtcStatus: rtcStatus,
            lastLog: logLine,
            updatedAtUTC: nowUTC
        )
    }

    private func flushHistoricalBatchAndHandleMetadata(on peripheral: CBPeripheral, meta: MetadataFrame) {
        // RTC Guard: check strap timestamp validity
        if meta.deviceTimestampUTC > 0 && meta.deviceTimestampUTC < FrameCodec.minValidRtcEpoch {
            if let cmdChar = proprietaryCharacteristics[Self.proprietaryCmdToStrapUUID] {
                sendSetClock(on: peripheral, cmdChar: cmdChar, reason: "deviceTs=\(meta.deviceTimestampUTC) < \(FrameCodec.minValidRtcEpoch)")
            } else {
                rtcStatus = "INVALID_NO_CMD_CHAR"
            }
        } else if meta.deviceTimestampUTC >= FrameCodec.minValidRtcEpoch && rtcStatus == "UNKNOWN" {
            rtcStatus = "VALID"
        }

        // Only handle 0x31 history end/complete when draining 0x2F batches
        guard meta.isHistoryEnd || meta.isHistoryComplete else { return }

        // 1. Commit buffered 0x2F samples to SQLite FIRST before any 0x17 ACK!
        if !historicalBatchBuffer.isEmpty {
            guard let db = pulseDB else {
                log("[HISTORY][ERROR] PulseDatabase unavailable; refusing to send 0x17 trim ACK.")
                updateSyncState(isSyncing: false, logLine: "ERROR: DB unavailable; 0x17 ACK withheld")
                return
            }
            let pending = historicalBatchBuffer
            do {
                let inserted = try db.insertHistoricalBatch(pending)
                historicalBatchBuffer.removeAll(keepingCapacity: true)
                historicalBatchCount += 1
                historicalSyncedCount += inserted
                lastSyncEpoch = Int64(Date().timeIntervalSince1970)
                log("[HISTORY] SQLite committed batch #\(historicalBatchCount): +\(inserted) new / \(pending.count) decoded (total=\(historicalSyncedCount))")
                updateSyncState(isSyncing: !meta.isHistoryComplete, logLine: "Committed batch #\(historicalBatchCount) (+\(inserted) rows)")
            } catch {
                log("[HISTORY][ERROR] SQLite commit FAILED (\(error.localizedDescription)); REFUSING to send 0x17 trim ACK to prevent data loss.")
                updateSyncState(isSyncing: false, logLine: "ERROR: SQLite commit failed; ACK withheld")
                return
            }
        }

        // 2. If HISTORY_COMPLETE, conclude sync cleanly
        if meta.isHistoryComplete {
            historyDrainActive = false
            historyPendingTrimPointer = nil
            lastSyncEpoch = Int64(Date().timeIntervalSince1970)
            log("[HISTORY] HISTORY_COMPLETE received. Total synced historical samples: \(historicalSyncedCount)")
            updateSyncState(isSyncing: false, logLine: "HISTORY_COMPLETE (total=\(historicalSyncedCount))")
            if mode == .historyTest {
                unsubscribeProprietaryAndFinish(on: peripheral)
            }
            return
        }

        // 3. Otherwise send 0x17 trim ACK for this committed batch to advance to next batch
        if meta.isHistoryEnd, meta.trimPointer > 0, let cmdChar = proprietaryCharacteristics[Self.proprietaryCmdToStrapUUID] {
            historyPendingTrimPointer = meta.trimPointer
            sendHistoricalTrimAck(on: peripheral, cmdChar: cmdChar, trimPointer: meta.trimPointer)
        }
    }

    private func resetHistoryIdleTimer(on peripheral: CBPeripheral) {
        guard historySawTriggerFrame, state == .collectingProprietary else { return }
        historyIdleTimer?.invalidate()
        historyIdleTimer = Timer.scheduledTimer(
            withTimeInterval: Self.historyIdleStopDuration,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, self.state == .collectingProprietary else { return }
            self.log("\n[HISTORY] No new packets for \(Int(Self.historyIdleStopDuration))s after 0x2F/0x24. Stopping cleanly.")
            self.unsubscribeProprietaryAndFinish(on: peripheral)
        }
    }

    private func sendLiveHROn(on peripheral: CBPeripheral, cmdChar: CBCharacteristic) {
        guard peripheral.state == .connected else {
            log("[LIVE_HR][ERROR] Peripheral disconnected before TOGGLE_REALTIME_HR ON write.")
            liveHROnWriteStatus = "ERROR (disconnected before write)"
            printSummary()
            disconnectAndFinish()
            return
        }

        liveHROnAttemptCount += 1
        let onPayload: [UInt8] = [0x23, 0x01, 0x03, 0x01]
        let onFrame = buildWhoopFrame(payload: onPayload)
        let onHex = formatHex(onFrame.data)
        liveHROnFrameHex = onHex
        let attemptLabel = liveHROnAttemptCount == 1 ? "attempt 1/2" : "retry attempt 2/2"
        log(String(format: "[LIVE_HR] Prepared TOGGLE_REALTIME_HR ON frame (%@, len=%d, payloadLen=%d, lengthField=0x%04X, crc8=0x%02X, crc32=0x%08X):", attemptLabel, onFrame.data.count, onPayload.count, onFrame.length, onFrame.crc8, onFrame.crc32))
        log("[LIVE_HR] TX ON  -> [\(onHex)]")
        pendingWriteLabel = "ON"
        liveHROnWriteStatus = "PENDING_RESPONSE (\(attemptLabel))"
        peripheral.writeValue(onFrame.data, for: cmdChar, type: .withResponse)
    }

    private func beginRecordShutdown(on peripheral: CBPeripheral) {
        guard !recordStopInProgress else { return }
        recordStopInProgress = true
        collectionTimer?.invalidate()
        collectionTimer = nil
        historyIdleTimer?.invalidate()
        historyIdleTimer = nil
        liveHRRetryTimer?.invalidate()
        liveHRRetryTimer = nil

        if peripheral.state == .connected, let batteryChar = targetCharacteristics[Self.batteryLevelUUID] {
            setState(.readingFinalBattery)
            log("\n[RECORD] Reading final 2A19 battery level before stopping...")
            finalBatteryTimer = Timer.scheduledTimer(
                withTimeInterval: 3.0,
                repeats: false
            ) { [weak self] _ in
                guard let self = self, self.state == .readingFinalBattery else { return }
                self.log("[TIMEOUT] Final 2A19 battery read timed out. Proceeding to stop live HR.")
                self.sendLiveHROffAndFinish(on: peripheral)
            }
            peripheral.readValue(for: batteryChar)
        } else {
            sendLiveHROffAndFinish(on: peripheral)
        }
    }

    private func sendLiveHROffAndFinish(on peripheral: CBPeripheral) {
        collectionTimer?.invalidate()
        collectionTimer = nil
        finalBatteryTimer?.invalidate()
        finalBatteryTimer = nil
        liveHRRetryTimer?.invalidate()
        liveHRRetryTimer = nil

        guard peripheral.state == .connected,
              let cmdChar = proprietaryCharacteristics[Self.proprietaryCmdToStrapUUID] else {
            liveHROffWriteStatus = "SKIPPED (not connected or 61080002 missing)"
            unsubscribeProprietaryAndFinish(on: peripheral)
            return
        }

        setState(.sendingLiveHROff)
        let offPayload: [UInt8] = [0x23, 0x02, 0x03, 0x00]
        let offFrame = buildWhoopFrame(payload: offPayload)
        let offHex = formatHex(offFrame.data)
        liveHROffFrameHex = offHex
        log(String(format: "[LIVE_HR] Prepared TOGGLE_REALTIME_HR OFF frame (len=%d, payloadLen=%d, lengthField=0x%04X, crc8=0x%02X, crc32=0x%08X):", offFrame.data.count, offPayload.count, offFrame.length, offFrame.crc8, offFrame.crc32))
        log("[LIVE_HR] TX OFF -> [\(offHex)]")
        pendingWriteLabel = "OFF"
        liveHROffWriteStatus = "PENDING_RESPONSE"
        peripheral.writeValue(offFrame.data, for: cmdChar, type: .withResponse)

        setState(.waitingAfterLiveHROff)
        log("[LIVE_HR] Waiting \(Self.liveHRStopWaitDuration)s after OFF command before unsubscribing...")
        liveHRStopWaitTimer = Timer.scheduledTimer(
            withTimeInterval: Self.liveHRStopWaitDuration,
            repeats: false
        ) { [weak self] _ in
            guard let self = self else { return }
            self.liveHRStopWaitTimer = nil
            self.unsubscribeProprietaryAndFinish(on: peripheral)
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didWriteValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        let label = pendingWriteLabel ?? "UNKNOWN"
        pendingWriteLabel = nil

        if let error = error {
            let nsError = error as NSError
            let statusText = "ERROR (domain=\(nsError.domain), code=\(nsError.code), msg=\(nsError.localizedDescription))"
            log("[LIVE_HR][ERROR] didWriteValueFor(\(shortProprietaryUUID(characteristic.uuid))) [\(label)]: \(statusText)")

            if label == "HISTORY" {
                historyCmdWriteStatus = statusText
                let isEncryptionError = nsError.domain == CBATTErrorDomain && (nsError.code == 15 || nsError.code == 5)
                if isEncryptionError && historyCmdAttemptCount < 2 {
                    log("[HISTORY] Encryption/authentication not ready (code=\(nsError.code)). Waiting \(Self.liveHRRetryDelay)s and retrying 0x16 once...")
                    liveHRRetryTimer = Timer.scheduledTimer(
                        withTimeInterval: Self.liveHRRetryDelay,
                        repeats: false
                    ) { [weak self] _ in
                        guard let self = self, self.state == .collectingProprietary else { return }
                        self.liveHRRetryTimer = nil
                        self.sendHistoryRequest(on: peripheral, cmdChar: characteristic)
                    }
                    return
                }
                log("[HISTORY] Aborting --history-test cleanly (0x16 write failed after \(historyCmdAttemptCount) attempt(s)).")
                unsubscribeProprietaryAndFinish(on: peripheral)
                return
            } else if label == "ON" {
                liveHROnWriteStatus = statusText
                let isEncryptionError = nsError.domain == CBATTErrorDomain && (nsError.code == 15 || nsError.code == 5)
                if isEncryptionError && liveHROnAttemptCount < 2 {
                    log("[LIVE_HR] Encryption/authentication not ready (code=\(nsError.code)). Waiting \(Self.liveHRRetryDelay)s and retrying TOGGLE_REALTIME_HR ON once...")
                    liveHRRetryTimer = Timer.scheduledTimer(
                        withTimeInterval: Self.liveHRRetryDelay,
                        repeats: false
                    ) { [weak self] _ in
                        guard let self = self, self.state == .collectingProprietary else { return }
                        self.liveHRRetryTimer = nil
                        self.sendLiveHROn(on: peripheral, cmdChar: characteristic)
                    }
                    return
                }

                log("[LIVE_HR] Aborting --live-hr-test cleanly (ON write failed after \(liveHROnAttemptCount) attempt(s)).")
                unsubscribeProprietaryAndFinish(on: peripheral)
                return
            } else if label == "OFF" {
                liveHROffWriteStatus = statusText
            }
            return
        }

        let statusText = "OK (no error)"
        log("[LIVE_HR] didWriteValueFor(\(shortProprietaryUUID(characteristic.uuid))) [\(label)]: \(statusText)")

        if label == "HISTORY" {
            historyCmdWriteStatus = statusText
            log("[HISTORY] Listening for buffered 0x2F batches and 0x31 metadata (max \(Int(Self.historyCollectionDuration))s, idle \(Int(Self.historyIdleStopDuration))s)...")
            collectionTimer?.invalidate()
            collectionTimer = Timer.scheduledTimer(
                withTimeInterval: Self.historyCollectionDuration,
                repeats: false
            ) { [weak self] _ in
                guard let self = self, self.state == .collectingProprietary else { return }
                self.log("\n[HISTORY] Max listen window (\(Int(Self.historyCollectionDuration))s) complete.")
                self.unsubscribeProprietaryAndFinish(on: peripheral)
            }
        } else if label == "SET_CLOCK" {
            rtcStatus = "SET_OK"
            log("[RTC] SET_CLOCK 0x0A acknowledged by strap.")
            updateSyncState(isSyncing: historyDrainActive, logLine: "RTC SET_CLOCK 0x0A OK")
        } else if label == "HISTORY_ACK" {
            log("[HISTORY] 0x17 trim ACK confirmed. Requesting next 0x2F batch via 0x16...")
            if let cmdChar = proprietaryCharacteristics[Self.proprietaryCmdToStrapUUID], historyDrainActive {
                sendHistoryRequest(on: peripheral, cmdChar: cmdChar)
            }
        } else if label == "ON" {
            liveHROnWriteStatus = statusText
            if mode == .record {
                // Trigger 0x16 historical backfill after live HR is confirmed ON so walk-away/overnight gaps sync
                if let cmdChar = proprietaryCharacteristics[Self.proprietaryCmdToStrapUUID] {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { [weak self] in
                        guard let self = self, self.state == .collectingProprietary, !self.historyDrainActive else { return }
                        self.log("[RECORD] Triggering post-connect 0x16 historical sync backfill...")
                        self.historyDrainActive = true
                        self.sendHistoryRequest(on: peripheral, cmdChar: cmdChar)
                    }
                }
                if let duration = recordDurationSeconds {
                    log("[RECORD] Recording live HR/RR to SQLite for \(Int(duration))s...")
                    collectionTimer?.invalidate()
                    collectionTimer = Timer.scheduledTimer(
                        withTimeInterval: duration,
                        repeats: false
                    ) { [weak self] _ in
                        guard let self = self, self.state == .collectingProprietary else { return }
                        self.log("\n[RECORD] Duration (\(Int(duration))s) complete.")
                        self.beginRecordShutdown(on: peripheral)
                    }
                } else {
                    log("[RECORD] Recording live HR/RR to SQLite continuously (press Ctrl+C to stop)...")
                }
            } else {
                log("[LIVE_HR] Starting \(Int(Self.liveHRCollectionDuration))s capture timer now that ON write succeeded...")
                collectionTimer?.invalidate()
                collectionTimer = Timer.scheduledTimer(
                    withTimeInterval: Self.liveHRCollectionDuration,
                    repeats: false
                ) { [weak self] _ in
                    guard let self = self, self.state == .collectingProprietary else { return }
                    self.log("\n[LIVE_HR] Capture window (\(Int(Self.liveHRCollectionDuration))s) complete.")
                    self.sendLiveHROffAndFinish(on: peripheral)
                }
            }
        } else if label == "OFF" {
            liveHROffWriteStatus = statusText
        }
    }

    private func unsubscribeProprietaryAndFinish(on peripheral: CBPeripheral) {
        collectionTimer?.invalidate()
        collectionTimer = nil
        finalizeSessionIfOpen()

        guard peripheral.state == .connected, !activeProprietaryNotifyChars.isEmpty else {
            printSummary()
            disconnectAndFinish()
            return
        }

        setState(.unsubscribingProprietary)
        pendingProprietaryUnsubscribes = Set(activeProprietaryNotifyChars.map { $0.uuid })

        unsubscribeTimer = Timer.scheduledTimer(
            withTimeInterval: Self.unsubscribeTimeoutInterval,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, self.state == .unsubscribingProprietary else { return }
            self.log("[TIMEOUT] Proprietary unsubscribe timeout (\(Int(Self.unsubscribeTimeoutInterval))s). Proceeding to disconnect.")
            self.pendingProprietaryUnsubscribes.removeAll()
            self.printSummary()
            self.disconnectAndFinish()
        }

        for characteristic in activeProprietaryNotifyChars {
            log("[PASSIVE] Unsubscribing via setNotifyValue(false, for: \(characteristic.uuid.uuidString))...")
            peripheral.setNotifyValue(false, for: characteristic)
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if Self.proprietaryTargetUUIDs.contains(characteristic.uuid) {
            if state == .subscribingProprietary {
                pendingProprietarySubscribes.remove(characteristic.uuid)

                if let error = error {
                    let nsError = error as NSError
                    let formatted = formatError(error)
                    log("[PASSIVE][ERROR] Subscription failed for \(characteristic.uuid.uuidString): \(formatted)")
                    proprietaryStats[characteristic.uuid]?.notifyEnabled = false
                    proprietaryStats[characteristic.uuid]?.errorDomain = nsError.domain
                    proprietaryStats[characteristic.uuid]?.errorCode = nsError.code
                    proprietaryStats[characteristic.uuid]?.errorMessage = nsError.localizedDescription
                    proprietaryStats[characteristic.uuid]?.statusNote = "ERROR"
                } else if characteristic.isNotifying {
                    log("[PASSIVE] Notifications ENABLED for \(characteristic.uuid.uuidString) (isNotifying = true).")
                    proprietaryStats[characteristic.uuid]?.notifyEnabled = true
                    proprietaryStats[characteristic.uuid]?.statusNote = "ENABLED"
                    if !activeProprietaryNotifyChars.contains(where: { $0.uuid == characteristic.uuid }) {
                        activeProprietaryNotifyChars.append(characteristic)
                    }
                } else {
                    log("[PASSIVE][ERROR] \(characteristic.uuid.uuidString) returned isNotifying = false with no error.")
                    proprietaryStats[characteristic.uuid]?.notifyEnabled = false
                    proprietaryStats[characteristic.uuid]?.statusNote = "DISABLED_BY_PERIPHERAL"
                }

                if pendingProprietarySubscribes.isEmpty {
                    startPassiveCollectionWindow(on: peripheral)
                }
                return
            }

            if state == .unsubscribingProprietary {
                pendingProprietaryUnsubscribes.remove(characteristic.uuid)
                if let error = error {
                    log("[PASSIVE][WARN] Unsubscribe error for \(characteristic.uuid.uuidString): \(formatError(error))")
                } else {
                    log("[PASSIVE] Unsubscribed from \(characteristic.uuid.uuidString) (isNotifying = \(characteristic.isNotifying)).")
                }
                if pendingProprietaryUnsubscribes.isEmpty {
                    unsubscribeTimer?.invalidate()
                    unsubscribeTimer = nil
                    printSummary()
                    disconnectAndFinish()
                }
                return
            }

            if let error = error {
                log("[PASSIVE][WARN] Unexpected notification state error for \(characteristic.uuid.uuidString): \(formatError(error))")
            } else {
                log("[PASSIVE] Notification state changed for \(characteristic.uuid.uuidString): isNotifying = \(characteristic.isNotifying)")
            }
            return
        }

        guard characteristic.uuid == Self.heartRateMeasurementUUID else { return }

        if state == .subscribingHeartRate {
            notifyStateTimer?.invalidate()
            notifyStateTimer = nil

            if let error = error {
                let formatted = formatError(error)
                log("[HR][ERROR] Failed to enable notifications for 2A37: \(formatted)")
                hrNotificationOutcome = .error(formatted)
                printSummary()
                disconnectAndFinish()
                return
            }

            if characteristic.isNotifying {
                log("[HR] Notifications ENABLED for 2A37 (isNotifying = true).")
                hrNotificationOutcome = .enabled
                setState(.collectingHeartRate)
                log("[HR] Listening for Heart Rate Measurement packets for up to \(Int(Self.heartRateCollectionDuration))s...")

                collectionTimer = Timer.scheduledTimer(
                    withTimeInterval: Self.heartRateCollectionDuration,
                    repeats: false
                ) { [weak self] _ in
                    guard let self = self, self.state == .collectingHeartRate else { return }
                    self.log("\n[HR] Collection window (\(Int(Self.heartRateCollectionDuration))s) complete.")
                    self.unsubscribeAndFinish(on: peripheral, characteristic: characteristic)
                }
            } else {
                log("[HR][ERROR] didUpdateNotificationStateFor returned isNotifying = false with no error.")
                hrNotificationOutcome = .disabledByPeripheral
                printSummary()
                disconnectAndFinish()
            }
            return
        }

        if state == .unsubscribingHeartRate {
            unsubscribeTimer?.invalidate()
            unsubscribeTimer = nil

            if let error = error {
                log("[HR][WARN] Error while unsubscribing from 2A37: \(formatError(error))")
            } else {
                log("[HR] Unsubscribed from 2A37 (isNotifying = \(characteristic.isNotifying)).")
            }
            printSummary()
            disconnectAndFinish()
            return
        }

        if let error = error {
            log("[HR][WARN] Unexpected notification state error for 2A37: \(formatError(error))")
        } else {
            log("[HR] Notification state changed for 2A37: isNotifying = \(characteristic.isNotifying)")
        }
    }

    private func unsubscribeAndFinish(on peripheral: CBPeripheral, characteristic: CBCharacteristic) {
        collectionTimer?.invalidate()
        collectionTimer = nil

        guard peripheral.state == .connected else {
            log("[HR] Skipping unsubscribe; peripheral is no longer connected.")
            printSummary()
            setState(.disconnected)
            finish(exitCode: 0)
            return
        }

        setState(.unsubscribingHeartRate)
        log("[HR] Unsubscribing via setNotifyValue(false, for: 2A37)...")

        unsubscribeTimer = Timer.scheduledTimer(
            withTimeInterval: Self.unsubscribeTimeoutInterval,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, self.state == .unsubscribingHeartRate else { return }
            self.log("[TIMEOUT] Unsubscribe confirmation timeout (\(Int(Self.unsubscribeTimeoutInterval))s). Proceeding to disconnect.")
            self.printSummary()
            self.disconnectAndFinish()
        }

        peripheral.setNotifyValue(false, for: characteristic)
    }

    private struct HeartRateParseError: Error {
        let reason: String
    }

    private func parseHeartRateMeasurement(_ data: Data, timestamp: String) -> Result<HeartRateMeasurement, HeartRateParseError> {
        let bytes = [UInt8](data)
        let hex = formatHex(data)

        guard bytes.count >= 2 else {
            return .failure(HeartRateParseError(reason: "Packet too short (\(bytes.count) byte(s)) [\(hex)]"))
        }

        let flags = bytes[0]
        let is16Bit = (flags & 0x01) != 0
        let contactBits = (flags & 0x06) >> 1
        let hasEnergyExpended = (flags & 0x08) != 0
        let hasRRIntervals = (flags & 0x10) != 0

        let sensorContact: String
        switch contactBits {
        case 2: sensorContact = "supported, not detected"
        case 3: sensorContact = "supported, detected"
        default: sensorContact = "not supported"
        }

        var offset = 1
        let bpm: Int
        if is16Bit {
            guard bytes.count >= offset + 2 else {
                return .failure(HeartRateParseError(reason: "Truncated 16-bit HR value (\(bytes.count) byte(s)) [\(hex)]"))
            }
            let raw = UInt16(bytes[offset]) | (UInt16(bytes[offset + 1]) << 8)
            bpm = Int(raw)
            offset += 2
        } else {
            bpm = Int(bytes[offset])
            offset += 1
        }

        var warningParts: [String] = []
        var energyExpendedKJ: UInt16?
        if hasEnergyExpended {
            if bytes.count >= offset + 2 {
                energyExpendedKJ = UInt16(bytes[offset]) | (UInt16(bytes[offset + 1]) << 8)
                offset += 2
            } else {
                warningParts.append("energy expended flag set but truncated")
                offset = bytes.count
            }
        }

        var rrIntervalsRaw: [UInt16] = []
        var rrIntervalsMs: [Double] = []
        if hasRRIntervals {
            let remaining = bytes.count - offset
            if remaining == 0 {
                warningParts.append("RR flag set but no RR bytes present")
            } else {
                let pairCount = remaining / 2
                for i in 0..<pairCount {
                    let base = offset + (i * 2)
                    let rawRR = UInt16(bytes[base]) | (UInt16(bytes[base + 1]) << 8)
                    rrIntervalsRaw.append(rawRR)
                    // Bluetooth SIG spec: RR-Interval resolution is 1/1024 second
                    rrIntervalsMs.append((Double(rawRR) / 1024.0) * 1000.0)
                }
                if remaining % 2 != 0 {
                    warningParts.append("trailing odd byte in RR-interval field")
                }
            }
        }

        let warning = warningParts.isEmpty ? nil : warningParts.joined(separator: "; ")
        return .success(HeartRateMeasurement(
            timestamp: timestamp,
            bpm: bpm,
            is16Bit: is16Bit,
            sensorContact: sensorContact,
            energyExpendedKJ: energyExpendedKJ,
            rrIntervalsRaw: rrIntervalsRaw,
            rrIntervalsMs: rrIntervalsMs,
            rawHex: hex,
            warning: warning
        ))
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if Self.proprietaryTargetUUIDs.contains(characteristic.uuid) {
            let now = Date()
            let timestamp = isoFormatter.string(from: now)
            if let error = error {
                proprietaryStats[characteristic.uuid]?.updateErrors += 1
                log("[\(timestamp)] [PASSIVE][ERROR] \(characteristic.uuid.uuidString): \(formatError(error))")
                return
            }
            guard let data = characteristic.value else {
                proprietaryStats[characteristic.uuid]?.updateErrors += 1
                log("[\(timestamp)] [PASSIVE][WARN] \(characteristic.uuid.uuidString): nil data")
                return
            }

            let bytes = [UInt8](data)
            let hex = FrameCodec.formatHex(bytes)
            let shortUUID = shortProprietaryUUID(characteristic.uuid)
            proprietaryStats[characteristic.uuid]?.packetCount += 1
            proprietaryStats[characteristic.uuid]?.totalBytes += data.count

            if mode == .historyTest {
                let frame = FrameCodec.validateFrame(data: data)
                historyPacketCount += 1
                if frame.crcValid {
                    historyCRCValidCount += 1
                } else {
                    historyCRCInvalidCount += 1
                }
                let typeKey = frame.packetType.map { String(format: "0x%02X", $0) } ?? "none"
                historyPacketTypeCounts[typeKey, default: 0] += 1

                if frame.packetType == FrameCodec.historicalDataPacketType {
                    historySawTriggerFrame = true
                    if let sample = FrameCodec.decodeHistoricalData(frame: frame, receivedAtUTC: timestamp) {
                        historicalBatchBuffer.append(sample)
                    }
                } else if frame.packetType == FrameCodec.commandResponsePacketType {
                    historySawTriggerFrame = true
                } else if frame.packetType == FrameCodec.metadataPacketType {
                    if let meta = FrameCodec.decodeMetadata(frame: frame) {
                        if pulseDB == nil {
                            let db = PulseDatabase()
                            if (try? db.open()) != nil {
                                pulseDB = db
                                historicalSyncedCount = db.countHistoricalSamples()
                            }
                        }
                        flushHistoricalBatchAndHandleMetadata(on: peripheral, meta: meta)
                    }
                }
                resetHistoryIdleTimer(on: peripheral)

                appendHistoryJSONL(
                    timestamp: timestamp,
                    uuid: characteristic.uuid.uuidString,
                    length: data.count,
                    packetType: frame.packetType,
                    crcValid: frame.crcValid,
                    hex: frame.rawHex
                )

                if historyPacketCount <= 10 || frame.packetType == 0x24 || frame.packetType == 0x31 || !frame.crcValid {
                    let crcTag = frame.crcValid ? "OK" : "FAIL"
                    log("[\(timestamp)] [HIST #\(historyPacketCount) \(shortUUID)] len=\(data.count) type=\(typeKey) crc=\(crcTag) hex=[\(frame.rawHex)]")
                } else if historyPacketCount % 50 == 0 {
                    log("[\(timestamp)] [HIST PROGRESS] packets=\(historyPacketCount) crcValid=\(historyCRCValidCount) crcInvalid=\(historyCRCInvalidCount) buffered=\(historicalBatchBuffer.count) synced=\(historicalSyncedCount)")
                }
                return
            }

            if mode == .record {
                let frame = FrameCodec.validateFrame(data: data)
                if frame.crcValid {
                    crcValidPacketCount += 1
                } else {
                    crcInvalidPacketCount += 1
                }
                if frame.packetType == FrameCodec.commandResponsePacketType {
                    commandResponseCount += 1
                } else if frame.packetType == FrameCodec.realtimeDataPacketType {
                    realtimeDataCount += 1
                }

                if let db = pulseDB, let sessionId = activeSessionId {
                    if db.insertRawPacket(
                        sessionId: sessionId,
                        receivedAtUTC: timestamp,
                        characteristicUUID: characteristic.uuid.uuidString,
                        packetType: frame.packetType,
                        length: data.count,
                        crcValid: frame.crcValid,
                        hex: hex
                    ) {
                        savedRawPacketCount += 1
                    }

                    if frame.packetType == FrameCodec.realtimeDataPacketType {
                        if let sample = FrameCodec.decodeRealtimeData(frame: frame, receivedAtUTC: timestamp) {
                            if db.insertRealtimeSample(sample, sessionId: sessionId) != nil {
                                savedSampleCount += 1
                            }
                            hrvCalculator.ingest(sampleTimestamp: now, rrIntervalsMs: sample.rrIntervalsMs)
                            let metrics = hrvCalculator.compute()
                            if let metrics = metrics {
                                lastHRVMetrics = metrics
                            }

                            let timeStr = timeOnlyFormatter.string(from: now)
                            let rrText = sample.rrIntervalsMs.isEmpty
                                ? "none"
                                : sample.rrIntervalsMs.map { String($0) }.joined(separator: ", ") + " ms"
                            let rmssdText = metrics.map { String(format: "%.1f ms", $0.rmssdMs) } ?? "--"
                            let sdnnText = metrics.map { String(format: "%.1f ms", $0.sdnnMs) } ?? "--"
                            log("[\(timeStr)] HR: \(sample.bpm) bpm | RR: \(rrText) | rMSSD: \(rmssdText) | SDNN: \(sdnnText) | CRC: OK | Saved: #\(savedSampleCount)")
                        } else {
                            hrvCalculator.markGap()
                            let timeStr = timeOnlyFormatter.string(from: now)
                            let reason = frame.crcValid ? "BAD_LEN" : "FAIL"
                            log("[\(timeStr)] [RX \(shortUUID)] 0x28 frame malformed | CRC: \(reason) | len=\(data.count)")
                        }
                    } else if frame.packetType == FrameCodec.historicalDataPacketType {
                        if let sample = FrameCodec.decodeHistoricalData(frame: frame, receivedAtUTC: timestamp) {
                            historicalBatchBuffer.append(sample)
                        }
                    } else if frame.packetType == FrameCodec.metadataPacketType {
                        if let meta = FrameCodec.decodeMetadata(frame: frame) {
                            flushHistoricalBatchAndHandleMetadata(on: peripheral, meta: meta)
                        }
                    } else if !frame.crcValid {
                        let timeStr = timeOnlyFormatter.string(from: now)
                        log("[\(timeStr)] [RX \(shortUUID)] packet CRC: FAIL | len=\(data.count)")
                    }
                }
                return
            }

            if mode == .liveHRTest {
                var typeTag = "type=n/a"
                var flagTag = ""
                if bytes.count >= 5 && bytes[0] == 0xAA {
                    let innerType = bytes[4]
                    typeTag = String(format: "type=0x%02X", innerType)
                    if innerType == 0x24 {
                        commandResponseCount += 1
                        flagTag = " [COMMAND_RESPONSE]"
                    } else if innerType == 0x28 {
                        realtimeDataCount += 1
                        flagTag = " [REALTIME_DATA]"
                    }
                }
                log("[\(timestamp)] [RX \(shortUUID)] len=\(data.count) \(typeTag)\(flagTag) hex=[\(hex)]")
            } else {
                let sofNote = bytes.first.map { String(format: "sof=0x%02X ", $0) } ?? ""
                log("[\(timestamp)] [FRAME] \(characteristic.uuid.uuidString) len=\(data.count) \(sofNote)hex=[\(hex)]")
            }

            appendJSONL(timestamp: timestamp, uuid: characteristic.uuid.uuidString, length: data.count, hex: hex)
            return
        }

        if state == .readingFinalBattery && characteristic.uuid == Self.batteryLevelUUID {
            finalBatteryTimer?.invalidate()
            finalBatteryTimer = nil
            if let error = error {
                log("[RECORD][WARN] Final 2A19 read error: \(formatError(error))")
            } else if let level = characteristic.value?.first {
                batteryEnd = Int(level)
                log("[RECORD] Final battery (2A19): \(level)%")
            }
            sendLiveHROffAndFinish(on: peripheral)
            return
        }

        if characteristic.uuid == Self.heartRateMeasurementUUID {
            let timestamp = isoFormatter.string(from: Date())
            if let error = error {
                hrDecodeErrors += 1
                log("[\(timestamp)] [HR][ERROR] 2A37 update error: \(formatError(error))")
                return
            }
            guard let data = characteristic.value else {
                hrDecodeErrors += 1
                log("[\(timestamp)] [HR][ERROR] 2A37 update returned nil data.")
                return
            }

            switch parseHeartRateMeasurement(data, timestamp: timestamp) {
            case .success(let m):
                hrMeasurements.append(m)
                var parts: [String] = [
                    "HR=\(m.bpm) bpm (\(m.is16Bit ? "16-bit" : "8-bit"))",
                    "contact=\(m.sensorContact)"
                ]
                if let energy = m.energyExpendedKJ {
                    parts.append("energy=\(energy) kJ")
                }
                if !m.rrIntervalsMs.isEmpty {
                    let formattedRR = zip(m.rrIntervalsRaw, m.rrIntervalsMs).map { raw, ms in
                        String(format: "%.1fms(raw=%u)", ms, raw)
                    }.joined(separator: ", ")
                    parts.append("RR=[\(formattedRR)]")
                }
                if let warning = m.warning {
                    parts.append("warning=\(warning)")
                }
                log("[\(m.timestamp)] [HR #\(hrMeasurements.count)] \(parts.joined(separator: " | ")) | raw=[\(m.rawHex)]")

            case .failure(let parseError):
                hrDecodeErrors += 1
                log("[\(timestamp)] [HR][DECODE_ERROR] \(parseError.reason)")
            }
            return
        }

        let isExpected = activeReadCharacteristic?.uuid == characteristic.uuid
        if isExpected {
            readTimer?.invalidate()
            readTimer = nil
            activeReadCharacteristic = nil
        }

        let label = characteristicLabel(characteristic.uuid)

        if let error = error {
            let formatted = formatError(error)
            log("[ERROR] \(label): \(formatted)")
            if Self.targetReadUUIDs.contains(characteristic.uuid) {
                readResults[characteristic.uuid] = .error(formatted)
            }
        } else if let data = characteristic.value {
            let hex = formatHex(data)
            log("[VALUE] \(label): \(data.count) byte(s) [\(hex)]")

            switch characteristic.uuid {
            case Self.manufacturerNameUUID:
                if let text = String(data: data, encoding: .utf8) {
                    manufacturerName = text
                    log("  Decoded UTF-8: \"\(text)\"")
                    readResults[characteristic.uuid] = .success("\"\(text)\" (hex: \(hex))")
                } else {
                    log("  Decoded UTF-8: <invalid UTF-8>")
                    readResults[characteristic.uuid] = .success("<invalid UTF-8> (hex: \(hex))")
                }

            case Self.batteryLevelUUID:
                if let level = data.first {
                    if batteryStart == nil {
                        batteryStart = Int(level)
                    }
                    let note = data.count == 1 ? "" : " (unexpected length: \(data.count))"
                    let rangeNote = level <= 100 ? "" : " (out of 0-100 range)"
                    log("  Decoded Battery Level: \(level)%\(note)\(rangeNote)")
                    readResults[characteristic.uuid] = .success("\(level)%\(note)\(rangeNote) (hex: \(hex))")
                } else {
                    log("  Decoded Battery Level: <empty payload>")
                    readResults[characteristic.uuid] = .success("<empty payload>")
                }

            default:
                log("  (Unexpected characteristic update)")
            }
        } else {
            log("[VALUE] \(label): nil (no data returned)")
            if Self.targetReadUUIDs.contains(characteristic.uuid) {
                readResults[characteristic.uuid] = .success("<nil>")
            }
        }

        if isExpected {
            issueNextRead(on: peripheral)
        }
    }

    private func printSummary() {
        log("\n================================")
        log("DIAGNOSTIC SUMMARY")
        log("================================")
        for uuid in Self.targetReadUUIDs {
            let label = characteristicLabel(uuid)
            switch readResults[uuid] {
            case .success(let value):
                log("\(label): OK -> \(value)")
            case .error(let message):
                log("\(label): ERROR -> \(message)")
            case .timeout:
                log("\(label): TIMEOUT (\(Int(Self.readTimeoutInterval))s)")
            case .notFound:
                log("\(label): NOT FOUND")
            case .notReadable(let props):
                log("\(label): NOT READABLE (properties: \(props))")
            case .skippedDisconnected:
                log("\(label): SKIPPED (disconnected)")
            case .none:
                log("\(label): NOT RUN")
            }
        }

        if mode == .heartRateTest {
            log("\n2A37 (Heart Rate Measurement Notifications):")
            switch hrNotificationOutcome {
            case .enabled:
                log("  Subscription: ENABLED")
            case .disabledByPeripheral:
                log("  Subscription: FAILED (isNotifying remained false without error)")
            case .error(let message):
                log("  Subscription: ERROR -> \(message)")
            case .timeout:
                log("  Subscription: TIMEOUT (\(Int(Self.notifyStateTimeoutInterval))s)")
            case .notFound:
                log("  Subscription: NOT FOUND")
            case .notNotifiable(let props):
                log("  Subscription: NOT NOTIFIABLE (properties: \(props))")
            case .notConnected:
                log("  Subscription: SKIPPED (not connected)")
            case .skippedDisconnected:
                log("  Subscription: SKIPPED (disconnected)")
            case .none:
                log("  Subscription: NOT RUN")
            }

            log("  Measurements received: \(hrMeasurements.count)")
            log("  Decode/update errors: \(hrDecodeErrors)")

            if case .enabled = hrNotificationOutcome, hrMeasurements.isEmpty {
                log("  Note: Notifications WERE successfully enabled (no authentication or subscription error), but 0 measurements were emitted during the window.")
            } else if !hrMeasurements.isEmpty {
                let bpms = hrMeasurements.map { $0.bpm }
                let totalRR = hrMeasurements.reduce(0) { $0 + $1.rrIntervalsMs.count }
                log("  HR range: min=\(bpms.min()!) bpm, max=\(bpms.max()!) bpm, last=\(bpms.last!) bpm")
                log("  Total RR intervals decoded: \(totalRR)")
            }
        }

        if mode == .passiveProprietary || mode == .liveHRTest || mode == .record || mode == .historyTest {
            log("\nPROPRIETARY SERVICE (\(Self.proprietaryServiceUUID.uuidString)):")
            if mode == .historyTest {
                let totalCRC = historyCRCValidCount + historyCRCInvalidCount
                let rateText = totalCRC > 0
                    ? String(format: "%.1f%% (%d/%d)", (Double(historyCRCValidCount) / Double(totalCRC)) * 100.0, historyCRCValidCount, totalCRC)
                    : "n/a"
                log("  TX 0x16 (SEND_HISTORICAL_DATA): \(historyCmdFrameHex ?? "<not built>") | writeStatus=\(historyCmdWriteStatus)")
                log("  NO 0x17 ACK/trim sent.")
                log("  CRC valid rate: \(rateText)")
                let breakdown = historyPacketTypeCounts.keys.sorted().map { "\($0): \(historyPacketTypeCounts[$0] ?? 0)" }.joined(separator: ", ")
                log("  Packet types: \(breakdown.isEmpty ? "none" : breakdown)")
            }
            if mode == .liveHRTest || mode == .record {
                log("  TX ON  (TOGGLE_REALTIME_HR=1): \(liveHROnFrameHex ?? "<not built>") | writeStatus=\(liveHROnWriteStatus)")
                log("  TX OFF (TOGGLE_REALTIME_HR=0): \(liveHROffFrameHex ?? "<not built>") | writeStatus=\(liveHROffWriteStatus)")
                log("  COMMAND_RESPONSE (0x24) frames: \(commandResponseCount)")
                log("  REALTIME_DATA (0x28) frames:    \(realtimeDataCount)")
            }
            if mode == .record {
                let totalCRC = crcValidPacketCount + crcInvalidPacketCount
                let rateText = totalCRC > 0
                    ? String(format: "%.1f%% (%d/%d)", (Double(crcValidPacketCount) / Double(totalCRC)) * 100.0, crcValidPacketCount, totalCRC)
                    : "n/a"
                log("  SQLite DB: \(pulseDB?.dbPath ?? "data/naivo_pulse.sqlite")")
                log("  Raw packets saved: \(savedRawPacketCount)")
                log("  HR samples saved:  \(savedSampleCount)")
                log("  CRC valid rate:    \(rateText)")
                if let batteryStart = batteryStart {
                    log("  Battery start:     \(batteryStart)%")
                }
                if let batteryEnd = batteryEnd {
                    log("  Battery end:       \(batteryEnd)%")
                }
                if let metrics = lastHRVMetrics {
                    log(String(format: "  Last HRV window:   rMSSD=%.1f ms | SDNN=%.1f ms | meanHR=%.1f bpm (n=%d, pairs=%d)", metrics.rmssdMs, metrics.sdnnMs, metrics.meanHRBpm, metrics.validIntervalCount, metrics.consecutivePairCount))
                } else {
                    log("  Last HRV window:   insufficient consecutive valid RR intervals")
                }
            }
            var ordered = proprietaryOrderedUUIDs
            for targetUUID in Self.proprietaryTargetUUIDs where !ordered.contains(targetUUID) {
                ordered.append(targetUUID)
            }
            var totalPackets = 0
            var totalBytes = 0
            for uuid in ordered {
                if let stats = proprietaryStats[uuid] {
                    let propsLabel: String
                    if let raw = stats.propertiesRaw {
                        propsLabel = "\(raw) (\(stats.propertiesText))"
                    } else {
                        propsLabel = stats.propertiesText
                    }
                    let errLabel: String
                    if let domain = stats.errorDomain, let code = stats.errorCode {
                        errLabel = " | error=\(domain):\(code) (\(stats.errorMessage ?? ""))"
                    } else {
                        errLabel = ""
                    }
                    if stats.isTarget {
                        totalPackets += stats.packetCount
                        totalBytes += stats.totalBytes
                        log("  [TARGET] \(uuid.uuidString) | props=\(propsLabel) | notifyEnabled=\(stats.notifyEnabled) | status=\(stats.statusNote)\(errLabel) | packets=\(stats.packetCount) | bytes=\(stats.totalBytes) | updateErrors=\(stats.updateErrors)")
                    } else {
                        log("  [OTHER]  \(uuid.uuidString) | props=\(propsLabel) | notifyEnabled=false (not subscribed)")
                    }
                }
            }
            log("  Total target packets received: \(totalPackets)")
            log("  Total target bytes received: \(totalBytes)")
            if let path = captureFilePath {
                log("  Capture file (JSONL): \(path)")
            } else {
                log("  Capture file (JSONL): <none>")
            }
            if mode == .passiveProprietary && totalPackets == 0 {
                log("  Observation: No spontaneous frames arrived during the passive capture window (zero writes).")
            }
        }
    }

    private func disconnectAndFinish() {
        guard let peripheral = target, peripheral.state == .connected || peripheral.state == .connecting else {
            setState(.completed)
            finish(exitCode: 0)
            return
        }

        setState(.disconnecting)
        log("\nDisconnecting cleanly...")
        central.cancelPeripheralConnection(peripheral)

        disconnectTimer = Timer.scheduledTimer(
            withTimeInterval: Self.disconnectTimeoutInterval,
            repeats: false
        ) { [weak self] _ in
            guard let self = self, !self.didFinishDiagnostic else { return }
            self.log("[TIMEOUT] Disconnect timeout (\(Int(Self.disconnectTimeoutInterval))s). Exiting.")
            self.setState(.completed)
            self.finish(exitCode: 0)
        }
    }
}

let args = CommandLine.arguments
var parsedDuration: TimeInterval?
if let idx = args.firstIndex(of: "--duration"), idx + 1 < args.count,
   let seconds = Double(args[idx + 1]), seconds > 0 {
    parsedDuration = seconds
}

let selectedMode: String
let scannerMode: String
let modeDescription: String
if args.contains("--history-test") {
    selectedMode = "history"
    scannerMode = "HISTORY_TEST"
    modeDescription = "Read-only (2A29, 2A19) + proprietary notify (0003/04/05) + SEND_HISTORICAL_DATA (0x16, zero trim)."
} else if args.contains("--record") {
    selectedMode = "record"
    scannerMode = "RECORD"
    let dur = parsedDuration.map { "\(Int($0))s" } ?? "continuous"
    modeDescription = "Local SQLite WAL record engine (\(dur)) + live HR/RR/HRV."
} else if args.contains("--live-hr-test") {
    selectedMode = "live-hr"
    scannerMode = "LIVE_HR_TEST"
    modeDescription = "Read-only (2A29, 2A19) + proprietary notify (0003/04/05) + TOGGLE_REALTIME_HR ON/OFF (45s)."
} else if args.contains("--hr-test") {
    selectedMode = "hr"
    scannerMode = "HR_TEST"
    modeDescription = "Read-only (2A29, 2A19) + HR notify (180D/2A37, max 60s); no writes."
} else if args.contains("--read-only") {
    selectedMode = "readonly"
    scannerMode = "READ_ONLY"
    modeDescription = "Read-only (2A29, 2A19); no writes, no notifications."
} else {
    selectedMode = "passive"
    scannerMode = "PASSIVE_PROPRIETARY"
    modeDescription = "Read-only (2A29, 2A19) + passive proprietary notify (61080003/04/05, max 90s); zero writes."
}

print("================================")
print("RAWBEAT CORE - BLE GATT INSPECTOR [\(scannerMode)]")
print(modeDescription)
print("================================")
fflush(stdout)

let scanner: RawBeatCore
switch selectedMode {
case "history":
    scanner = RawBeatCore(mode: .historyTest)
case "record":
    scanner = RawBeatCore(mode: .record, recordDurationSeconds: parsedDuration)
case "live-hr":
    scanner = RawBeatCore(mode: .liveHRTest)
case "hr":
    scanner = RawBeatCore(mode: .heartRateTest)
case "readonly":
    scanner = RawBeatCore(mode: .readOnly)
default:
    scanner = RawBeatCore(mode: .passiveProprietary)
}
RunLoop.main.run()
