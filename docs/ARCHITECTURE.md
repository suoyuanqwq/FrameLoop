# Recording lifecycle and time bases

## Ownership

- `RecordingService`: main-thread user commands and state snapshots. Publishes notifications, counts segments and keeps the last saved segment available if a later segment fails.
- `RecordingControl`: shared across all segments. Stop is sticky and atomic; pause/resume commands are single-consumer. Segment replacement does not reset a stop request.
- `CaptureProjection`: sole owner of the MediaProjection and VirtualDisplay, including the system stop callback. It stays alive during segment finalization/export and is closed once the entire session ends.
- `RecordingSession`: one MP4 segment and its worker. Owns video encoder, audio pipeline, muxer and output item. During orientation handoff, its media objects close before another segment opens; the service decides whether to continue.
- `VideoStartState`: carries the one-time output format from orientation pre-roll into muxer setup. A replacement codec clears this cache. The first retained video frame must be a keyframe.

A MediaProjection grant is consumed once. Orientation changes reuse the same VirtualDisplay; they do not create another projection or bypass user consent. A system cancellation is propagated to the shared control, even while a segment is exporting.

## Audio time bases

Playback uses two different positions:

1. `realFrames`: frames actually read from AudioRecord, used only with its hardware timestamps.
2. `outputFrames`: the continuous timeline submitted to the AAC encoder, including silence for gaps.

`PlaybackTimeline` clips late/overlapping real data against already-published output. It never adds synthesized silence to the hardware sample counter. `PlaybackCadence` uses absolute deadlines, so 3 ms polling cannot turn every 10 ms audio block into a 12 ms block.

The microphone and playback producers own separate bounded PCM queues. `AudioTap` and `PcmMixer` consume those queues on the muxer worker. Genuine read errors still propagate; a playback gap is not itself a read error. If the platform provides neither meaningful hardware timestamps nor distinguishable backlog, the implementation conservatively avoids replaying already-filled intervals; it cannot infer audio that Android never supplies.

## Pause and orientation

`PauseTimeline` removes paused intervals from output audio and video. Resuming video waits for a new keyframe. Rotation changes are debounced before starting a new MP4 segment. Stops are checked again on the main thread before the next worker is started.

## Verification limits

The host tests cover time calculations, PCM assembly, source filtering and command semantics. They do not emulate MediaCodec or vendor MediaProjection behavior. A real-device test is still required for cold starts, orientation changes, long captures, pause/resume and captures interrupted by another system recording feature.
