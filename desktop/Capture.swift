import AppKit
import ScreenCaptureKit
import VideoToolbox
import AVFoundation

final class Capture: NSObject, SCStreamOutput, SCStreamDelegate {
    let queue = DispatchQueue(label: "dev.rupom.lanremote.capture", qos: .userInteractive)
    var stream: SCStream?
    var encoder: VTCompressionSession?
    var onEnd: (() -> Void)?
    var lastImage: CVPixelBuffer?
    var heartbeat: DispatchSourceTimer?
    var lastTime = CMTime.zero

    func start(_ display: SCDisplay, sound: Bool) async throws {
        let settings = SCStreamConfiguration()
        let scale = min(1.0, min(1920.0/Double(display.width), 1080.0/Double(display.height)))
        settings.width = max(2, Int(Double(display.width)*scale)/2*2)
        settings.height = max(2, Int(Double(display.height)*scale)/2*2)
        settings.minimumFrameInterval = CMTime(value: 1, timescale: 30)
        settings.pixelFormat = kCVPixelFormatType_32BGRA
        settings.showsCursor = true
        settings.capturesAudio = sound
        settings.sampleRate = 48000
        settings.channelCount = 2
        settings.excludesCurrentProcessAudio = true
        let status = VTCompressionSessionCreate(allocator: nil, width: Int32(settings.width),
            height: Int32(settings.height), codecType: kCMVideoCodecType_H264, encoderSpecification: nil,
            imageBufferAttributes: nil, compressedDataAllocator: nil, outputCallback: { _,_,status,_,sample in
                if status == noErr, let sample { Capture.encoded(sample) }
            }, refcon: nil, compressionSessionOut: &encoder)
        guard status == noErr, let encoder else { throw NSError(domain: NSOSStatusErrorDomain,code: Int(status)) }
        let props: [CFString:Any] = [
            kVTCompressionPropertyKey_RealTime: true,
            kVTCompressionPropertyKey_AllowFrameReordering: false,
            kVTCompressionPropertyKey_ProfileLevel: kVTProfileLevel_H264_Baseline_AutoLevel,
            kVTCompressionPropertyKey_MaxKeyFrameInterval: 30,
            kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration: 1,
            kVTCompressionPropertyKey_AverageBitRate: 6_000_000,
            kVTCompressionPropertyKey_ExpectedFrameRate: 30
        ]
        for (key,value) in props { VTSessionSetProperty(encoder,key:key,value:value as CFTypeRef) }
        let filter = SCContentFilter(display: display, excludingWindows: [])
        let stream = SCStream(filter: filter, configuration: settings, delegate: self)
        self.stream = stream
        try stream.addStreamOutput(self, type: .screen, sampleHandlerQueue: queue)
        if sound { try stream.addStreamOutput(self, type: .audio, sampleHandlerQueue: queue) }
        try await stream.startCapture()
        // A newly connected viewer needs an IDR even if the desktop is stationary.
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now()+0.5, repeating: 0.5)
        timer.setEventHandler { [weak self] in
            guard let self, let image = self.lastImage else { return }
            if CMClockGetTime(CMClockGetHostTimeClock()).seconds - self.lastTime.seconds > 0.4 {
                self.encode(image)
            }
        }
        heartbeat = timer
        timer.resume()
    }
    func stop() {
        onEnd = nil
        stream?.stopCapture(completionHandler: nil)
        stream = nil
        heartbeat?.cancel()
        heartbeat = nil
        queue.sync {
            if let encoder { VTCompressionSessionInvalidate(encoder) }
            encoder = nil
            lastImage = nil
        }
    }
    func stream(_ stream: SCStream, didStopWithError error: Error) {
        DispatchQueue.main.async { [weak self] in self?.onEnd?() }
    }
    func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
        guard encoder != nil, sample.isValid else { return }
        if type == .screen, let image = sample.imageBuffer {
            guard let metadata = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
                as? [[SCStreamFrameInfo:Any]], let status = metadata.first?[.status] as? Int,
                status == SCFrameStatus.complete.rawValue else { return }
            lastImage = image
            encode(image)
        } else if type == .audio {
            guard let fmt = sample.formatDescription else {return}
            let format = AVAudioFormat(cmAudioFormatDescription: fmt)
            guard format.commonFormat == .pcmFormatFloat32, format.channelCount == 2,
                  format.sampleRate == 48000, sample.numSamples > 0,
                  let pcm = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(sample.numSamples)) else { return }
            pcm.frameLength = pcm.frameCapacity
            guard CMSampleBufferCopyPCMDataIntoAudioBufferList(sample, at: 0, frameCount: Int32(sample.numSamples),
                into: pcm.mutableAudioBufferList) == noErr, let channels = pcm.floatChannelData else { return }
            if format.isInterleaved { lr_audio(channels[0], sample.numSamples*2) }
            else {
                var values = [Float](repeating: 0, count: sample.numSamples*2)
                for i in 0..<sample.numSamples {
                    values[i*2] = channels[0][i]
                    values[i*2+1] = channels[1][i]
                }
                lr_audio(values, values.count)
            }
        }
    }
    private func encode(_ image: CVPixelBuffer) {
        guard let encoder else {return}
        lastTime = CMClockGetTime(CMClockGetHostTimeClock())
        VTCompressionSessionEncodeFrame(encoder, imageBuffer: image, presentationTimeStamp: lastTime,
            duration: .invalid, frameProperties: nil, sourceFrameRefcon: nil, infoFlagsOut: nil)
    }
    private static func encoded(_ sample: CMSampleBuffer) {
        guard let data = sample.dataBuffer, let format = sample.formatDescription else {return}
        let attr = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[String:Any]]
        let key = attr?.first?[kCMSampleAttachmentKey_NotSync as String] as? Bool != true
        var sps, pps: UnsafePointer<UInt8>?
        var ns = 0, np = 0
        if key {
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex:0,
                parameterSetPointerOut:&sps, parameterSetSizeOut:&ns, parameterSetCountOut:nil, nalUnitHeaderLengthOut:nil)
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex:1,
                parameterSetPointerOut:&pps, parameterSetSizeOut:&np, parameterSetCountOut:nil, nalUnitHeaderLengthOut:nil)
        }
        let n = CMBlockBufferGetDataLength(data)
        var bytes = [UInt8](repeating: 0, count: n)
        if CMBlockBufferCopyDataBytes(data, atOffset:0, dataLength:n, destination:&bytes) == noErr {
            lr_video(bytes, n, key ? 1 : 0, 1, sps, ns, pps, np)
        }
    }
}
