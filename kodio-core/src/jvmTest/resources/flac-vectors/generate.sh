#!/bin/sh
# Regenerates the FLAC fixtures in this directory with ffmpeg.
# Each file carries the STREAMINFO MD5 of its source audio, which FlacConformanceTest checks.
set -eu
cd "$(dirname "$0")"
FF="ffmpeg -hide_banner -loglevel error -y"
TONE="aevalsrc=0.5*sin(2*PI*440*t)+0.1*(random(0)-0.5)|0.4*sin(2*PI*660*t)+0.1*(random(1)-0.5):d=0.25"

for mode in indep left_side right_side mid_side; do
  $FF -f lavfi -i "$TONE:s=44100" -af apad=pad_dur=0.1 -ch_mode $mode -compression_level 8 -c:a flac -sample_fmt s16 "stereo16-$mode.flac"
done
$FF -f lavfi -i "$TONE:s=44100" -metadata "title=Fixture Title" -metadata "artist=Fixture Artist" -metadata "album=Fixture Album" \
  -metadata track=3/12 -metadata date=2024-05-01 -metadata genre=Test -c:a flac -sample_fmt s16 stereo16-tagged.flac
$FF -f lavfi -i "aevalsrc=0.5*sin(2*PI*440*t)+0.1*(random(0)-0.5):d=0.25:s=8000" -compression_level 0 -c:a flac -sample_fmt s16 mono16-fixed.flac
$FF -f lavfi -i "$TONE:s=48000" -c:a flac -sample_fmt s32 -bits_per_raw_sample 24 stereo24.flac
$FF -f lavfi -i "$TONE:s=22050" -af "aformat=sample_fmts=u8,aformat=sample_fmts=s16" -c:a flac -sample_fmt s16 stereo16-wasted-bits.flac
$FF -f lavfi -i "$TONE:s=44100" -frame_size 192 -c:a flac -sample_fmt s16 stereo16-blocksize192.flac
$FF -f lavfi -i "aevalsrc=0.4*sin(2*PI*220*t)|0.4*sin(2*PI*330*t)|0.3*sin(2*PI*440*t)|0.2*sin(2*PI*55*t)|0.2*sin(2*PI*550*t)|0.2*sin(2*PI*660*t):d=0.1:s=48000:c=5.1" -c:a flac -sample_fmt s16 surround51.flac
