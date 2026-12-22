#!/usr/bin/env python3
"""Audit a local screen-recording MP4 without decoding every frame or using a device."""

import argparse
import json
import math
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path
from fractions import Fraction


BIT_RATE_NOTE = "ffprobe format.bit_rate (whole container, including audio and mux overhead; not encoder target)"
FORMAT_FIELDS = (
    "format=format_name,duration,bit_rate:format_tags=major_brand,compatible_brands:"
    "stream=index,codec_type,codec_name,width,height,channels,sample_rate,time_base,duration,"
    "avg_frame_rate,r_frame_rate,has_b_frames,nb_frames:stream_disposition=attached_pic"
)


def integer(value):
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


def ratio(value):
    try:
        result = Fraction(value)
        return result if result > 0 else None
    except (TypeError, ValueError, ZeroDivisionError):
        return None


def number(value):
    try:
        result = float(value)
        return result if math.isfinite(result) else None
    except (TypeError, ValueError, OverflowError):
        return None


def mp4_brand(major, compatible):
    # ffprobe's MOV-family format_name alone also matches QuickTime, 3GP and MJ2.
    if not major or major == "qt  " or major.startswith(("3gp", "3g2", "mj2", "mjp2")):
        return False
    brands = [major] + [compatible[i:i + 4] for i in range(0, len(compatible), 4)]
    return any(re.fullmatch(r"(?:iso[0-9a-z]|mp4[0-9a-z]|avc1|hvc1|hev1|av01|M4V |MSNV|dash|cmfc|cmfs)", b)
               for b in brands)


class PacketAudit:
    def __init__(self, stream):
        self.stream = stream
        self.video = stream.get("codec_type") == "video"
        self.time_base = ratio(stream.get("time_base"))
        b_frames = integer(stream.get("has_b_frames"))
        self.may_reorder = self.video and (b_frames is None or b_frames > 0)
        self.count = self.discard = self.corrupt = 0
        self.no_pts = self.no_dts = 0
        self.bad_dts = self.pts_backsteps = self.duplicate_pts = 0
        self.first_dts = self.last_dts = self.prev_pts = None
        self.min_pts = self.max_pts = None
        self.display_first = self.display_last = None
        self.display_count = 0
        self.seen_pts = set() if self.video else None

    def push(self, pts, dts, flags):
        self.count += 1
        self.discard += "D" in flags
        self.corrupt += "C" in flags
        if dts is None:
            self.no_dts += 1
        else:
            if self.first_dts is None:
                self.first_dts = dts
            if self.last_dts is not None and dts <= self.last_dts:
                self.bad_dts += 1
            self.last_dts = dts
        if pts is None:
            self.no_pts += 1
            return
        if self.prev_pts is not None and pts < self.prev_pts:
            self.pts_backsteps += 1
        duplicate = pts in self.seen_pts if self.video else pts == self.prev_pts
        self.duplicate_pts += duplicate
        if self.video:
            self.seen_pts.add(pts)
        self.prev_pts = pts
        self.min_pts = pts if self.min_pts is None else min(self.min_pts, pts)
        self.max_pts = pts if self.max_pts is None else max(self.max_pts, pts)
        if self.video and "D" not in flags:
            self.display_count += 1
            self.display_first = pts if self.display_first is None else min(self.display_first, pts)
            self.display_last = pts if self.display_last is None else max(self.display_last, pts)

    def finish(self, errors):
        stream = self.stream
        index = stream["index"]
        name = f"{stream['codec_type']} stream {index}"
        if not self.count:
            errors.append(f"{name}: no packets")
        if not self.time_base:
            errors.append(f"{name}: invalid time_base")
        if self.no_pts or self.no_dts:
            errors.append(f"{name}: missing packet PTS ({self.no_pts}) or DTS ({self.no_dts})")
        if self.bad_dts:
            errors.append(f"{name}: DTS is not strictly increasing ({self.bad_dts} packets)")
        if self.duplicate_pts:
            errors.append(f"{name}: duplicate PTS ({self.duplicate_pts} packets)")
        if self.pts_backsteps and not self.may_reorder:
            errors.append(f"{name}: PTS regressed without declared video reordering ({self.pts_backsteps} packets)")
        if self.corrupt:
            errors.append(f"{name}: {self.corrupt} packets marked corrupt by the demuxer")

        def seconds(value):
            return float(value * self.time_base) if value is not None and self.time_base else None

        result = {
            "index": index, "codec": stream.get("codec_name"),
            "time_base": str(self.time_base) if self.time_base else None,
            "packets": self.count, "discard_packets": self.discard, "corrupt_packets": self.corrupt,
            "first_dts_s": seconds(self.first_dts), "last_dts_s": seconds(self.last_dts),
            "min_pts_s": seconds(self.min_pts), "max_pts_s": seconds(self.max_pts),
            "missing_pts": self.no_pts, "missing_dts": self.no_dts,
            "non_increasing_dts": self.bad_dts, "pts_backsteps_in_decode_order": self.pts_backsteps,
            "duplicate_pts": self.duplicate_pts, "may_reorder_pts": self.may_reorder,
        }
        if self.video:
            fps = None
            if self.time_base and self.display_count >= 2 and self.display_last > self.display_first:
                span = (self.display_last - self.display_first) * self.time_base
                fps = float((self.display_count - 1) / span)
            else:
                errors.append(f"{name}: need at least two different presentation timestamps to measure FPS")
            result.update(width=integer(stream.get("width")), height=integer(stream.get("height")),
                          display_packets=self.display_count, fps_measured=fps,
                          avg_frame_rate_reported=stream.get("avg_frame_rate"),
                          r_frame_rate_reported=stream.get("r_frame_rate"),
                          nb_frames_reported=integer(stream.get("nb_frames")),
                          has_b_frames=integer(stream.get("has_b_frames")))
        else:
            result.update(channels=integer(stream.get("channels")), sample_rate=integer(stream.get("sample_rate")))
        return result


def packet_scan(command, audits, errors):
    fields = ["-show_packets", "-show_entries", "packet=stream_index,pts,dts,flags", "-of", "compact=p=0:nk=0"]
    # Drain stdout incrementally; put diagnostics in a private temporary file to
    # avoid a full stderr pipe blocking ffprobe while reading stdout.
    with tempfile.TemporaryFile(dir="/tmp") as diagnostic:
        with subprocess.Popen(command + fields, stdout=subprocess.PIPE, stderr=diagnostic,
                              text=True, encoding="utf-8", errors="replace") as proc:
            for line in proc.stdout:
                if not line.startswith("stream_index="):
                    continue
                values = dict(item.split("=", 1) for item in line.strip().split("|") if "=" in item)
                audit = audits.get(integer(values.get("stream_index")))
                if audit is not None:
                    audit.push(integer(values.get("pts")), integer(values.get("dts")), values.get("flags", ""))
            code = proc.wait()
        diagnostic.seek(0)
        detail = diagnostic.read(4096).decode("utf-8", errors="replace").strip()
    if code or detail:
        errors.append(f"ffprobe packet scan (exit {code}): {detail or 'no diagnostic'}")


def check(args, report):
    errors = report["errors"]
    try:
        path = Path(args.file).expanduser().resolve(strict=True)
        if not path.is_file():
            raise OSError("not a regular file")
        report["file"] = str(path)
    except (OSError, RuntimeError) as exc:
        errors.append(f"cannot read {args.file}: {exc}")
        return 2

    env = dict(os.environ, LC_ALL="C")
    cmd = [args.ffprobe, "-v", "error", "-protocol_whitelist", "file", "-i", str(path)]
    try:
        probe = subprocess.run(cmd + ["-show_entries", FORMAT_FIELDS, "-of", "json"],
                               capture_output=True, text=True, encoding="utf-8", errors="replace", env=env)
    except OSError as exc:
        errors.append(f"cannot run ffprobe: {exc}")
        return 2
    detail = probe.stderr.strip()
    if probe.returncode or detail:
        errors.append(f"ffprobe metadata (exit {probe.returncode}): {detail[:4096] or 'no diagnostic'}")
        if probe.returncode:
            return 1
    try:
        data = json.loads(probe.stdout)
    except ValueError as exc:
        errors.append(f"invalid ffprobe metadata: {exc}")
        return 1

    fmt = data.get("format", {})
    tags = fmt.get("tags", {})
    major = tags.get("major_brand", "")
    compat = tags.get("compatible_brands", "")
    format_name = fmt.get("format_name", "")
    duration = number(fmt.get("duration"))
    bitrate = integer(fmt.get("bit_rate"))
    report["container"] = {"format": format_name, "major_brand": major, "compatible_brands": compat,
                           "duration_s": duration, "bit_rate_bps": bitrate, "bit_rate_source": BIT_RATE_NOTE}
    if "mp4" not in format_name.split(",") or not mp4_brand(major, compat):
        errors.append(f"not a recognized MP4 container (format={format_name!r}, major_brand={major!r})")
        return 1
    if duration is None or duration <= 0:
        errors.append("container duration is unavailable or non-positive")
    if bitrate is None or bitrate <= 0:
        errors.append("container format.bit_rate is unavailable or non-positive")
    elif args.min_bitrate is not None and bitrate < args.min_bitrate:
        errors.append(f"container bit rate {bitrate} bit/s is below {args.min_bitrate} bit/s")
    if bitrate is not None and args.max_bitrate is not None and bitrate > args.max_bitrate:
        errors.append(f"container bit rate {bitrate} bit/s exceeds {args.max_bitrate} bit/s")

    streams = data.get("streams", [])
    videos = [s for s in streams if s.get("codec_type") == "video" and not s.get("disposition", {}).get("attached_pic")]
    audios = [s for s in streams if s.get("codec_type") == "audio"]
    if len(videos) != 1:
        errors.append(f"expected exactly one video track (excluding cover art), found {len(videos)}")
    if args.audio_mode == "present" and not audios:
        errors.append("expected at least one audio track")
    if args.audio_mode == "absent" and audios:
        errors.append(f"expected no audio tracks, found {len(audios)}")
    if args.audio_tracks is not None and len(audios) != args.audio_tracks:
        errors.append(f"expected {args.audio_tracks} audio tracks, found {len(audios)}")
    if not videos:
        return 1

    audits = {}
    for stream in videos + audios:
        index = stream.get("index")
        if not isinstance(index, int) or index in audits:
            errors.append(f"invalid or duplicate stream index: {index!r}")
            return 1
        audits[index] = PacketAudit(stream)
        if stream.get("codec_name") in (None, "none", "unknown"):
            errors.append(f"stream {index}: unknown codec")
        keys = ("width", "height") if audits[index].video else ("sample_rate", "channels")
        for key in keys:
            if (integer(stream.get(key)) or 0) <= 0:
                errors.append(f"stream {index}: invalid {key}")
    try:
        packet_scan(cmd, audits, errors)
    except OSError as exc:
        errors.append(f"could not complete ffprobe packet scan: {exc}")
        return 2
    report["video"] = [audits[s["index"]].finish(errors) for s in videos]
    report["audio"] = [audits[s["index"]].finish(errors) for s in audios]
    video = report["video"][0]
    resolution = (video["width"], video["height"])
    if args.resolution is not None and args.resolution != resolution:
        errors.append(f"encoded resolution {resolution[0]}x{resolution[1]} != "
                      f"{args.resolution[0]}x{args.resolution[1]}")
    fps = video["fps_measured"]
    if fps is not None and args.fps is not None and abs(fps - args.fps) > args.fps_tolerance:
        errors.append(f"measured {fps:.3f} fps is not within {args.fps_tolerance:g} fps of {args.fps:g}")
    return int(bool(errors))


def resolution_arg(raw):
    match = re.fullmatch(r"([1-9][0-9]*)[xX]([1-9][0-9]*)", raw)
    if not match:
        raise argparse.ArgumentTypeError("expected WIDTHxHEIGHT")
    return tuple(int(part) for part in match.groups())


def nonnegative_int(raw):
    value = integer(raw)
    if value is None or value < 0:
        raise argparse.ArgumentTypeError("expected a nonnegative integer")
    return value


def nonnegative_number(raw):
    value = number(raw)
    if value is None or value < 0:
        raise argparse.ArgumentTypeError("expected a finite nonnegative number")
    return value


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__, epilog=(
        "Measured FPS = (non-discard video packets - 1) / presentation timestamp span. "
        "DTS is checked per track in decode order; B-frame PTS can go backwards in that order. "
        "Negative initial timestamps (e.g. B-frame reorder / AAC delay) are permitted. "
        "Exit 0 = pass, 1 = a media check failed, 2 = invocation / environment error."
    ))
    parser.add_argument("file", metavar="FILE.mp4", help="path to a local recording")
    parser.add_argument("--resolution", "--expect-resolution", type=resolution_arg, metavar="WIDTHxHEIGHT",
                        help="expected encoded dimensions (before any display rotation)")
    audio = parser.add_mutually_exclusive_group()
    audio.add_argument("--audio", "--expect-audio", dest="audio_mode", choices=("any", "present", "absent"),
                       default="any", help="expected audio track presence")
    audio.add_argument("--require-audio", dest="audio_mode", action="store_const", const="present")
    audio.add_argument("--no-audio", dest="audio_mode", action="store_const", const="absent")
    parser.add_argument("--audio-tracks", type=nonnegative_int, metavar="N", help="expected exact audio track count")
    parser.add_argument("--fps", "--expect-fps", type=nonnegative_number, metavar="FPS", help="expected measured FPS")
    parser.add_argument("--fps-tolerance", type=nonnegative_number, default=1.0, metavar="FPS",
                        help="absolute FPS tolerance (default: 1.0)")
    parser.add_argument("--min-bitrate", type=nonnegative_int, metavar="BPS", help="minimum container bit/s")
    parser.add_argument("--max-bitrate", type=nonnegative_int, metavar="BPS", help="maximum container bit/s")
    parser.add_argument("--ffprobe", default=os.environ.get("FFPROBE", "ffprobe"), help="ffprobe executable")
    parser.add_argument("--json", action="store_true", help="emit machine-readable results")
    args = parser.parse_args()
    if args.fps == 0:
        parser.error("--fps must be positive")
    if args.min_bitrate is not None and args.max_bitrate is not None and args.min_bitrate > args.max_bitrate:
        parser.error("--min-bitrate cannot exceed --max-bitrate")
    return args


def print_text(report):
    print(f"{'PASS' if report['ok'] else 'FAIL'}: {report['file']}")
    if report["container"]:
        container = report["container"]
        print(f"Container: {container['major_brand']!r}, duration {container['duration_s']} s, "
              f"bit rate {container['bit_rate_bps']} bit/s ({BIT_RATE_NOTE})")
    for video in report["video"]:
        fps = video["fps_measured"]
        measured = f"{fps:.3f}" if fps is not None else "unavailable"
        print(f"Video #{video['index']}: {video['codec']} {video['width']}x{video['height']}, "
              f"measured {measured} fps; ffprobe avg_frame_rate {video['avg_frame_rate_reported']}")
    print(f"Audio tracks checked: {len(report['audio'])}")
    for audio in report["audio"]:
        print(f"Audio #{audio['index']}: {audio['codec']}, {audio['channels']} channel(s), {audio['sample_rate']} Hz")
    for track in report["video"] + report["audio"]:
        print(f"Track #{track['index']}: {track['packets']} packets; DTS "
              f"{track['first_dts_s']} to {track['last_dts_s']} s, PTS "
              f"{track['min_pts_s']} to {track['max_pts_s']} s; "
              f"PTS backsteps in decode order: {track['pts_backsteps_in_decode_order']}")
    for error in report["errors"]:
        print(f"  - {error}", file=sys.stderr)


def main():
    args = parse_args()
    report = {"file": args.file, "container": None, "video": [], "audio": [], "errors": []}
    status = check(args, report)
    report["ok"] = status == 0
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print_text(report)
    return status


if __name__ == "__main__":
    sys.exit(main())
