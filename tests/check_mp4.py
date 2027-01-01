"""Read-only MP4 check. Requires Python 3.9+, ffprobe and ffmpeg on PATH."""
import argparse
import json
import subprocess
from pathlib import Path

def probe(path, stream, fields):
    proc = subprocess.run(["ffprobe", "-v", "error", "-select_streams", stream,
                           "-show_entries", fields, "-of", "json", "-i", str(path)],
                          check=True, stdout=subprocess.PIPE)
    return json.loads(proc.stdout)

def inspect_stream(path, selector):
    info = probe(path, selector, "stream=codec_name,width,height,duration,time_base:stream_side_data=rotation")
    if not info.get("streams"):
        return None
    stream = info["streams"][0]
    packets = probe(path, selector, "packet=pts,dts,flags")["packets"]
    if len(packets) < 2:
        raise ValueError(f"{selector} has too few samples")
    for key in ["pts","dts"]:
        if any(int(b[key]) <= int(a[key]) for a,b in zip(packets, packets[1:])):
            raise ValueError(f"{selector} timestamps out of order ({key})")
    if selector == "v:0":
        if stream["codec_name"] != "h264" or "K" not in packets[0]["flags"]:
            raise ValueError("Expected H.264 starting at a key frame")
        if int(packets[0]["pts"]) != 0:
            raise ValueError("Video does not start at t=0")
        stream["keyframes"] = sum("K" in p["flags"] for p in packets)
    elif stream["codec_name"] != "aac":
        raise ValueError("Expected AAC")
    stream["packets"] = len(packets)
    return stream

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file",type=Path)
    parser.add_argument("--seconds", type=float, help="expected duration if the buffer was full")
    parser.add_argument("--tolerance", type=float, default=2.0,
                        help="allowance in seconds for keyframe and encoder timing")
    parser.add_argument("--audio", choices=["yes","no","either"], default="either")
    parser.add_argument("--size", help="expected encoded width and height, e.g. 1280x720, before rotation")
    args = parser.parse_args()
    video = inspect_stream(args.file, "v:0")
    audio = inspect_stream(args.file, "a:0")
    if not video:
        raise ValueError("Missing video")
    print(json.dumps({"video":video,"audio":audio}, indent=2))
    if args.size is not None and args.size != f"{video['width']}x{video['height']}":
        raise ValueError("Unexpected encoded video dimensions")
    if args.audio != "either" and (args.audio == "yes") != bool(audio):
        raise ValueError("Unexpected audio track configuration")
    if args.seconds is not None and abs(float(video["duration"])-args.seconds)>args.tolerance:
        raise ValueError("Video length outside expected window")
    # Preserve the clock of variable-rate video even when decoding to the null sink.
    subprocess.run(["ffmpeg", "-v", "error", "-nostdin", "-xerror", "-i", str(args.file),
                    "-fps_mode", "passthrough", "-enc_time_base:v", "1:90000",
                    "-f", "null", "-"], check=True)
    print("MP4 stream checks and full decode passed.")

if __name__ == "__main__":
    main()
