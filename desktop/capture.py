"""GTK desktop capture. Encoded frames go directly to the native WebRTC transport."""
import os
import secrets
import gi
gi.require_version("Gst", "1.0")
gi.require_version("GstApp", "1.0")
from gi.repository import Gio, GLib, Gst, GstApp

Gst.init(None)
service = "org.freedesktop.portal.Desktop"
root = "/org/freedesktop/portal/desktop"
interface = "org.freedesktop.portal.ScreenCast"
V = GLib.Variant


class Picker:
    def __init__(self, on_closed):
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.loop = GLib.MainLoop()
        self.session = None
        self.closed = None
        self.on_closed = on_closed

    def request(self, method, signature, *args, **options):
        token = "lr" + secrets.token_hex(12)
        options["handle_token"] = V("s", token)
        result = []
        sender = self.bus.get_unique_name()[1:].replace(".", "_")
        path = root + "/request/" + sender + "/" + token

        def response(_bus, _sender, _path, _iface, _name, parameters):
            result.extend(parameters.unpack())
            self.loop.quit()

        sub = self.bus.signal_subscribe(service, "org.freedesktop.portal.Request", "Response",
                                        path, None, Gio.DBusSignalFlags.NONE, response)
        try:
            self.bus.call_sync(service, root, interface, method, V(signature, (*args, options)),
                               None, Gio.DBusCallFlags.NONE, 10000, None)
            self.loop.run()
        finally:
            self.bus.signal_unsubscribe(sub)
        if not result or result[0]:
            raise RuntimeError("Screen sharing was cancelled.")
        return result[1]

    def select(self):
        self.session = self.request("CreateSession", "(a{sv})",
                                    session_handle_token=V("s", "lr"+secrets.token_hex(12)))["session_handle"]
        self.closed = self.bus.signal_subscribe(service, "org.freedesktop.portal.Session", "Closed",
                                                self.session, None, Gio.DBusSignalFlags.NONE,
                                                lambda *_: self.on_closed("Screen sharing ended."))
        self.request("SelectSources", "(oa{sv})", self.session, types=V("u", 1), cursor_mode=V("u", 2))
        node, info = self.request("Start", "(osa{sv})", self.session, "")["streams"][0]
        result, fds = self.bus.call_with_unix_fd_list_sync(
            service, root, interface, "OpenPipeWireRemote", V("(oa{sv})", (self.session, {})),
            None, Gio.DBusCallFlags.NONE, 10000, None, None)
        return node, fds.get(result.unpack()[0]), info.get("size", (1920, 1080))

    def close(self):
        self.loop.quit()
        if self.closed:
            self.bus.signal_unsubscribe(self.closed)
        if self.session:
            self.bus.call(service, self.session, "org.freedesktop.portal.Session", "Close", None,
                          None, Gio.DBusCallFlags.NONE, 3000, None, None)


class Capture:
    def __init__(self, native, fail):
        self.native, self.fail = native, fail
        self.pipelines = []
        self.portal = self.fd = None

    def start(self, monitor, audio):
        if monitor:
            left, top, width, height = monitor
            source = (f"ximagesrc use-damage=false show-pointer=true startx={left} starty={top} "
                      f"endx={left+width-1} endy={top+height-1}")
        else:
            self.portal = Picker(self.fail)
            node, self.fd, (width, height) = self.portal.select()
            source = f"pipewiresrc fd={self.fd} path={node} do-timestamp=true"
        w, h = width//2*2, height//2*2
        if Gst.ElementFactory.find("x264enc"):
            encoder = "x264enc tune=zerolatency speed-preset=veryfast bitrate=6000 key-int-max=30 bframes=0 byte-stream=true"
        elif Gst.ElementFactory.find("openh264enc"):
            encoder = "openh264enc bitrate=6000000 gop-size=30 ! h264parse config-interval=-1"
        else:
            raise RuntimeError("Install the GStreamer x264 or OpenH264 encoder.")
        self.pipeline(f"{source} ! queue leaky=downstream max-size-buffers=2 ! videorate ! "
                      f"videoconvert ! videoscale ! video/x-raw,format=I420,width={w},height={h},framerate=30/1 ! "
                      f"{encoder} ! video/x-h264,stream-format=byte-stream,"
                      "alignment=au,profile=constrained-baseline", False)
        if audio:
            self.pipeline("pulsesrc device=@DEFAULT_MONITOR@ ! audioconvert ! audioresample ! "
                          "audio/x-raw,format=F32LE,rate=48000,channels=2,layout=interleaved", True)
        return width, height

    def pipeline(self, desc, audio):
        pipe = Gst.parse_launch(desc+" ! appsink name=output emit-signals=true sync=false max-buffers=2 drop=true")
        self.pipelines.append(pipe)
        pipe.get_by_name("output").connect("new-sample", self.sample, audio)
        bus = pipe.get_bus()
        bus.add_signal_watch()
        bus.connect("message::error", lambda _, m: self.fail(m.parse_error()[0].message))
        bus.connect("message::eos", lambda *_: self.fail("Capture ended."))
        if pipe.set_state(Gst.State.PLAYING) == Gst.StateChangeReturn.FAILURE:
            raise RuntimeError("Capture failed. Check the selected display and audio device.")

    def sample(self, sink, audio):
        sample = sink.pull_sample()
        if not sample:
            return Gst.FlowReturn.EOS
        buf = sample.get_buffer()
        data = buf.extract_dup(0, buf.get_size())
        if audio:
            self.native.lr_audio(data, len(data)//4)
        else:
            self.native.lr_video(data, len(data), not buf.has_flags(Gst.BufferFlags.DELTA_UNIT), 0, None, 0, None, 0)
        return Gst.FlowReturn.OK

    def stop(self):
        for pipe in self.pipelines:
            pipe.get_bus().remove_signal_watch()
            pipe.set_state(Gst.State.NULL)
        if self.fd is not None:
            os.close(self.fd)
        if self.portal:
            self.portal.close()
