# Demo video script (<3 min)

Target: show the full loop — teach, train, recognize — with real latency on
camera, with the phone on a tripod and the creator's hands free. No third-party
trademarks or copyrighted music in the recording.

| t | beat | shot |
|---|------|------|
| 0:00–0:20 | Problem: creator filming solo, hands full (props, instrument, cooking), phone across the room, can't touch it. | Wide shot: phone on a tripod, creator several feet back. |
| 0:20–0:55 | Teach: create two gestures on camera — type a name nobody could have predicted (say "Banana twist"), pick what it triggers — then record ~8 demos of each, plus ~10 no-command clips (hand down, hand out of frame, scratching nose). Counter increments; a badly framed demo is rejected on screen. | Screen capture of the app: the slot editor, then the preview with the green hand skeleton tracking the hand. |
| 0:55–1:25 | Train: one tap uploads demos; terminal on the Arm64 instance shows training + int8 quantization finishing in about a second; the ~40 KiB model downloads back. | Split screen: phone + cloud terminal. `train_report.json` shows `machine: aarch64`. |
| 1:25–2:15 | Recognize: airplane mode ON (privacy + offline point). Perform gesture one → recording toggles, phone beeps/vibrates, and the screen shows *your* name for it. Gesture two → its action fires. Then move around, gesture casually, reach off camera — nothing fires (the no-command class works). | Continuous shot, no cuts, to prove latency and the absence of false triggers. The overlay shows the user-chosen name + confidence. |
| 2:15–2:45 | Numbers: before/after table — classifier size fp32 vs int8, on-device p50/p95 (XNNPACK on/off), end-to-end pipeline latency, training time on Arm64. | Overlay of `benchmarks/results/` tables. |
| 2:45–3:00 | Close: cloud personalizes, Arm edge recognizes — private, offline, instant. | Logo card. |

Shot notes:
- Portrait, front camera, room lights on — the app's supported envelope. Don't
  demo backlit or in the dark; that is outside v1 scope and it will show.
- One hand visible at a time; two hands in frame is out of scope.
- Pick gesture names on camera that obviously are not built in — it is the clearest
  way to show there is no fixed vocabulary underneath.
- Frame yourself so the gesturing hand sits comfortably inside the preview. The
  overlay makes it obvious the moment the hand is lost.

Checklist before recording:
- [ ] Real demos recorded on the demo device (not the bundled synthetic model)
- [ ] `benchmarks/run_device_latency.sh` results fresh on the demo device
- [ ] `benchmarks/run_device_pipeline.sh` run while gesturing, results committed
- [ ] Airplane-mode shot actually in airplane mode
- [ ] No music; room tone or voiceover only
