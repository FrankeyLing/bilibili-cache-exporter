"""Check one exported file against the two original, separately cached tracks."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
from dataclasses import dataclass
import av


@dataclass
class Track:
    meta: dict
    timescale: object
    pts: list
    dts: list
    packets: list
    flags: list
    nalsize: int


def read_track(file, kind, source):
    with av.open(str(file)) as c:
        types = sorted(s.type for s in c.streams)
        if types != ([kind] if source else ['audio', 'video']):
            raise ValueError(f'{file}: wrong stream list {types}')
        s = next(t for t in c.streams if t.type == kind)
        cc, tb = s.codec_context, s.time_base
        params = dict(codec=cc.name, profile=cc.profile)
        if kind == 'video':
            params.update(width=cc.width, height=cc.height, format=cc.pix_fmt)
        else:
            params.update(sample_rate=cc.sample_rate, layout=cc.layout.name)
        extra = cc.extradata or b''
        nalwidth = 0
        if cc.name in ('hevc','h264') and extra[:1] == b'\x01':
            nalwidth = (extra[21 if cc.name == 'hevc' else 4] & 3) + 1
        pts, dts, packets, flags = [], [], [], []
        sha = hashlib.sha256()
        presentation_end = 0
        for p in c.demux(s):
            if not p.size:
                continue
            if p.is_corrupt or p.pts is None or p.dts is None:
                raise ValueError(f'{file} {kind} packet {len(pts)}: corrupt or no timestamps')
            b = bytes(p)
            packets.append(b)
            sha.update(b)
            pts.append(p.pts)
            dts.append(p.dts)
            flags.append(p.is_keyframe)
            presentation_end = max(presentation_end, p.pts + (p.duration or 0))
        if not pts:
            raise ValueError(f'{file} {kind} is empty')
        meta = dict(format=params, time_base=str(tb), packets=len(pts), payload_bytes=sum(map(len, packets)),
                    payload_sha256=sha.hexdigest(), codec_config_sha256=hashlib.sha256(extra).hexdigest(),
                    keyframes=sum(flags), first_pts_s=float(min(pts)*tb), first_dts_s=float(dts[0]*tb),
                    end_s=float(presentation_end*tb), duration_s=float(s.duration*tb) if s.duration is not None else None)
        return Track(meta, tb, pts, dts, packets, flags, nalwidth)


def split_nals(packet, size):
    # Only representational differences in the NAL length field are acceptable.
    result = []
    offset = 0
    while offset < len(packet):
        length = int.from_bytes(packet[offset:offset+size], 'big')
        offset += size
        if not length or offset+length > len(packet):
            raise ValueError('Invalid length-prefixed video sample')
        result.append(packet[offset:offset+length])
        offset += length
    return result


def decode_track(file, kind):
    with av.open(str(file)) as c:
        s = next(t for t in c.streams if t.type == kind)
        cc = s.codec_context
        cc.thread_count = 4
        cc.thread_type = 'AUTO'
        cc.options = {'err_detect': 'explode'}
        frames = samples = 0
        last = None
        backwards = 0
        for frame in c.decode(s):
            if frame.is_corrupt or frame.pts is None:
                raise ValueError(f'{file} {kind}: corrupt or missing timestamp at frame {frames}')
            if last is not None and frame.pts <= last:
                backwards += 1
            last = frame.pts
            frames += 1
            samples += getattr(frame, 'samples', 0)
        return dict(frames=frames, samples_per_channel=samples, non_increasing_pts=backwards)


def compare(src, dst):
    mismatches, normalized = [], 0
    for i, (a,b) in enumerate(zip(src.packets,dst.packets)):
        if a == b:
            continue
        if src.nalsize and dst.nalsize and src.nalsize != dst.nalsize and split_nals(a, src.nalsize) == split_nals(b, dst.nalsize):
            normalized += 1
        else:
            mismatches.append(i)
    result = dict(
        packets_compared=min(len(src.pts), len(dst.pts)),
        mismatched_packets=len(mismatches), first_mismatches=mismatches[:5],
        normalized_nal_prefixes=normalized, count_delta=len(dst.pts)-len(src.pts),
        keyframe_flag_changes=sum(a!=b for a,b in zip(src.flags,dst.flags)),
        same_codec_configuration=src.meta['codec_config_sha256']==dst.meta['codec_config_sha256'],
        non_increasing_dts=sum(a>=b for a,b in zip(dst.dts,dst.dts[1:])),
    )
    # One tick of the larger time base, plus one microsecond of rounding.
    limit = max(float(src.timescale),float(dst.timescale)) + 1e-6
    result['timing_tolerance_s'] = limit
    for name in ['pts','dts']:
        diff = [float(y * dst.timescale - x * src.timescale) for x,y in zip(getattr(src,name),getattr(dst,name))]
        result[name + '_max_abs_error_s'] = max(map(abs,diff))
        result[name + '_out_of_tolerance'] = sum(abs(x)>limit for x in diff)
    result['end_delta_s'] = dst.meta['end_s'] - src.meta['end_s']
    result['format_matches'] = src.meta['format'] == dst.meta['format']
    result['payload_pass'] = not (mismatches or result['count_delta'])
    result['timing_pass'] = not (result['non_increasing_dts'] or result['pts_out_of_tolerance'] or
                                 result['dts_out_of_tolerance'] or abs(result['end_delta_s'])>limit)
    return result


def main():
    p = argparse.ArgumentParser()
    p.add_argument('output',type=Path)
    p.add_argument('--video',type=Path,required=True)
    p.add_argument('--audio',type=Path,required=True)
    p.add_argument('--report',type=Path)
    p.add_argument('--packets-only',action='store_true',help='Diagnostic run without decoding')
    args = p.parse_args()
    report = {'output':args.output.name, 'pyav':av.__version__, 'full_decode':not args.packets_only}
    ok = True
    for kind, path in [('video',args.video),('audio',args.audio)]:
        src = read_track(path,kind,True)
        dst = read_track(args.output,kind,False)
        stats = compare(src,dst)
        part = report[kind] = dict(source=src.meta,exported=dst.meta,comparison=stats)
        good = (stats['format_matches'] and stats['payload_pass'] and stats['timing_pass'] and
                stats['same_codec_configuration'] and not stats['normalized_nal_prefixes'] and
                stats['keyframe_flag_changes'] == 0)
        if not args.packets_only:
            try:
                for side, f in [('source',path),('exported',args.output)]:
                    part[side]['decoded'] = decode_track(f,kind)
                decoded = part['exported']['decoded']
                stats['decode_pass'] = decoded == part['source']['decoded'] and decoded['frames']>0 and decoded['non_increasing_pts']==0
            except Exception as e:
                stats['decode_pass'] = False
                stats['decode_error'] = str(e)
            good = good and stats['decode_pass']
        ok = ok and good
        del src,dst
    report['status'] = ('packets_only_pass' if args.packets_only else 'pass') if ok else 'fail'
    result = json.dumps(report,ensure_ascii=True,indent=2)
    print(result)
    if args.report:
        args.report.write_text(result+'\n',encoding='utf-8')
    return 0 if ok else 1

if __name__=='__main__':
    sys.exit(main())
