import Foundation

struct HRVMetrics {
    let rmssdMs: Double
    let sdnnMs: Double
    let meanHRBpm: Double
    let validIntervalCount: Int
    let consecutivePairCount: Int
}

final class HRVCalculator {
    private struct RREntry {
        let timestamp: Date
        let rrMs: Double
        let segmentId: UInt64
    }

    private let maxWindowSeconds: TimeInterval
    private let maxIntervals: Int
    private let minConsecutiveIntervals: Int

    private var entries: [RREntry] = []
    private var currentSegmentId: UInt64 = 0
    private var lastSampleTimestamp: Date?

    init(
        maxWindowSeconds: TimeInterval = 60.0,
        maxIntervals: Int = 120,
        minConsecutiveIntervals: Int = 5
    ) {
        self.maxWindowSeconds = maxWindowSeconds
        self.maxIntervals = maxIntervals
        self.minConsecutiveIntervals = minConsecutiveIntervals
    }

    /// Record a sample's RR intervals in order. Invalid RR intervals break contiguity
    /// so successive differences never bridge gaps or invalid values.
    func ingest(sampleTimestamp: Date, rrIntervalsMs: [UInt16]) {
        if let prev = lastSampleTimestamp, sampleTimestamp.timeIntervalSince(prev) > 5.0 {
            currentSegmentId += 1
        }
        lastSampleTimestamp = sampleTimestamp

        if rrIntervalsMs.isEmpty {
            return
        }

        for rr in rrIntervalsMs {
            if FrameCodec.isValidRRForHRV(rr) {
                entries.append(RREntry(
                    timestamp: sampleTimestamp,
                    rrMs: Double(rr),
                    segmentId: currentSegmentId
                ))
            } else {
                currentSegmentId += 1
            }
        }

        prune(now: sampleTimestamp)
    }

    func markGap() {
        currentSegmentId += 1
    }

    private func prune(now: Date) {
        let cutoff = now.addingTimeInterval(-maxWindowSeconds)
        entries.removeAll { $0.timestamp < cutoff }
        if entries.count > maxIntervals {
            entries.removeFirst(entries.count - maxIntervals)
        }
    }

    func compute() -> HRVMetrics? {
        guard entries.count >= minConsecutiveIntervals else {
            return nil
        }

        // Verify there is at least one run of `minConsecutiveIntervals` contiguous valid intervals.
        var maxRun = 1
        var currentRun = 1
        for i in 1..<entries.count {
            if entries[i].segmentId == entries[i - 1].segmentId {
                currentRun += 1
                if currentRun > maxRun {
                    maxRun = currentRun
                }
            } else {
                currentRun = 1
            }
        }
        guard maxRun >= minConsecutiveIntervals else {
            return nil
        }

        // rMSSD over strictly adjacent intervals sharing the same contiguous segmentId.
        var sumSquaredDiffs = 0.0
        var pairCount = 0
        for i in 1..<entries.count {
            if entries[i].segmentId == entries[i - 1].segmentId {
                let diff = entries[i].rrMs - entries[i - 1].rrMs
                sumSquaredDiffs += diff * diff
                pairCount += 1
            }
        }
        guard pairCount >= (minConsecutiveIntervals - 1) else {
            return nil
        }
        let rmssd = sqrt(sumSquaredDiffs / Double(pairCount))

        // SDNN (sample standard deviation across valid intervals in window).
        let n = Double(entries.count)
        let meanRR = entries.reduce(0.0) { $0 + $1.rrMs } / n
        let variance = entries.reduce(0.0) { acc, entry in
            let delta = entry.rrMs - meanRR
            return acc + (delta * delta)
        } / max(n - 1.0, 1.0)
        let sdnn = sqrt(variance)

        let meanHR = meanRR > 0 ? (60000.0 / meanRR) : 0.0

        return HRVMetrics(
            rmssdMs: rmssd,
            sdnnMs: sdnn,
            meanHRBpm: meanHR,
            validIntervalCount: entries.count,
            consecutivePairCount: pairCount
        )
    }
}
