# MotionKey

**Teach your phone a hand gesture in 30 seconds. It recognizes it forever — offline, private, instant.**

MotionKey lets creators teach a tripod-mounted phone their own **hand gestures**, performed *in front of* the camera from across the room. A cloud pipeline on **Arm64 infrastructure** trains a personalized model from a handful of demos, compresses it with int8 quantization, and ships it back. The **Arm-powered Pixel** then watches for those gestures continuously and fully offline — MediaPipe Hand Landmarker for the hand, a tiny personalized LiteRT model for *your* gestures — firing actions like taking a photo, starting or stopping a video recording, or advancing a teleprompter. Hands full, phone across the room, nothing to touch.

**Cloud for personalized training + optimization. Edge for always-on private inference.** Both halves run on Arm.

*Arm Create: AI Optimization Challenge 2026 — Mobile AI track.*

## Why it should win

- **A personal model, not a generic one.** Gesture recognizers ship with a fixed vocabulary. MotionKey has none: you name your own gestures, invent the motion, and pick what each triggers. Those choices are trained into the model and travel back with it — nothing in the app, trainer, or server has a gesture list compiled in.
- **The hard part is done right.** Landmarks are normalized *per sequence*, not per frame, so position, distance, and framing cancel out while the hand's motion survives. Per-frame normalization would flatten a swipe into a constant; the [tests](trainer/tests/test_data.py) pin the difference in both Python and Kotlin.
- **A real optimization story, honestly measured.** int8 quantization cuts the classifier to ~⅓ its size with no accuracy loss. Every number here traces to a script in [`benchmarks/`](benchmarks/) and a committed results file.
- **Built for the failure mode that kills gesture demos:** an explicit *do nothing* class (including *no hand in frame*), surfaced as **Prevent accidental triggers**, that the app **refuses to train without**, confidence + debounce + latch + cooldown gating so one performance fires exactly one action, and an allocation-free classification hot path off the main thread.
- **Recognition is asked for, never assumed.** Opening the gesture screen used to start classifying immediately, so navigating to it while your hand was up fired an action nobody asked for — with a recording gesture bound, that is a take started by opening a screen. Now a landing page shows what your gestures do, one button starts recognition, and even then the camera has to watch you do nothing for two consecutive windows before anything can fire. The guarantee lives in the pipeline, not the UI: a pipeline is born disarmed and the gate is never offered a window until it arms.
- **It always tells you why.** Every recognition window ends in a named state — *collecting movement*, *low confidence*, *confirming*, *cooldown active*, *no action mapped* — shown large enough to read from across the room. A confident prediction that does nothing without an explanation is not a representable state.
- **Private by construction.** After training, airplane mode changes nothing. No video, image, or landmark leaves the phone during recognition.

## Scope of v1 (deliberate)

One visible hand · three custom gestures + the system-managed *do nothing* class · one person · front camera · clear indoor lighting. No full-body or multi-person recognition. The limits are enforced in the app and server, not hidden.

---

## Architecture

```mermaid
flowchart LR
    subgraph phone["Pixel phone · capture and offline inference"]
        camera[Front camera] --> landmarks[MediaPipe<br/>hand landmarks]
        landmarks --> recorder[Demo recorder<br/>CSV sequences]
        landmarks --> pipeline[Gesture pipeline<br/>LiteRT + trigger gate]
        model_store[(Installed int8 model<br/>and class metadata)] --> pipeline
        pipeline --> actions[Creator actions<br/>photo · video · teleprompter]
    end

    subgraph cloud["Arm64 cloud · personalized training"]
        api[FastAPI session API] --> dataset[(Per-build<br/>gesture dataset)]
        dataset --> trainer[TensorFlow<br/>1D-CNN trainer]
        trainer --> quantizer[int8 quantization]
    end

    recorder -->|upload landmarks| api
    quantizer -->|download model + labels| model_store
```

The cloud is used only to build a personalized model. Once installed, camera
frames, recognition, and actions stay on the phone and work without a network
connection. See [the architecture notes](docs/architecture.md) for the full data
path and design rationale.

---

## Requirements

| For | Need | Check |
|---|---|---|
| Trainer + server | **Python 3.11** (pinned in [`.python-version`](.python-version); TensorFlow 2.19 has no 3.13 wheels) | `python3.11 --version` |
| Android build | **JDK 17+**, Android SDK 35, ~2 GB disk | `java -version` |
| Phone | Pixel with USB debugging, `adb` on PATH | `adb devices` |
| Phone → server link | `adb reverse` tunnel, **re-established every session** | `adb reverse --list` |
| First build only | Network (downloads Gradle, dependencies, and the 7.5 MB MediaPipe model) | — |

`./scripts/check_env.sh` covers the toolchain rows and prints a fix hint per
missing item. It does **not** check the tunnel — that one is per-session, so
verify it with `adb reverse --list` (see [The USB tunnel](#the-usb-tunnel-read-this-before-you-tap-build)).

## Happy path: fresh checkout → working Pixel demo

Every command below is copy-paste, run **from the repository root** unless stated.

```bash
# 1. Set up the trainer + server (creates trainer/.venv on Python 3.11,
#    installs everything, runs 106 passing tests). ~30 s.
./scripts/setup.sh

# 2. Confirm your toolchain before touching the phone.
./scripts/check_env.sh

# 3. Validate the whole ML pipeline with no phone at all:
#    synthesize → train → quantize → benchmark.
./benchmarks/run_host_pipeline.sh
#    → benchmarks/results/host-<arch>/results.md

# 4. Start the server (uses trainer/.venv; leave it running).
./scripts/serve.sh
```

In a second terminal:

```bash
# 5. Build and install the app. First run downloads Gradle + the MediaPipe model.
cd android
./gradlew test            # 465 JVM unit tests per build variant
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
cd ..

# 6. Point the phone at your server over the USB cable.
#    NOT a one-time step — re-run it whenever you replug, reboot, or restart adb.
./scripts/connect_pixel.sh   # adb reverse tcp:8000 tcp:8000
adb reverse --list           # must print: tcp:8000 tcp:8000
```

Then on the phone — put it on a tripod in portrait, front camera facing you, lights on:

7. Launch **MotionKey** and grant camera access. You land on **Teach** — the full screen, no camera: a one-line model status, your gesture cards, a **＋ Teach a new gesture** tile, and the *Prevent accidental triggers* card. A persistent bar at the bottom carries the app's three destinations — **Teach · Control · Media** — and each page owns the whole window and does one job. Every screen has a **?** in its top-right corner; anything this README explains, the app will explain in four lines from inside the screen it is about.
8. Tap **＋ Teach a new gesture**. A setup screen of its own opens: type any name ("Banana twist"), then pick the shortcut it fires from three tiles — **📷 take a photo · 🎥 start or stop video recording · 📜 next teleprompter line**. Each of the three leaves something you can open, needs no other action to have run first, and can be understood on its own — that is the bar for being in the list at all ([why three](#three-actions-each-complete-on-its-own)). Tap **Test action** to run it there and then — the real action, the real buzz, the real capture, no model needed — so you know what you are binding before you record anything. **Save gesture**, and repeat for up to three.
9. A gesture card answers three questions and stops: **Banana twist** with a `Ready ✓` or `3 more needed` chip, **📷 Take a photo** underneath, and `8 examples` beside a row of dots. One button — **Record examples**, then **Re-record** — and a `•••` holding *Change name or action* and *Delete gesture*, each behind a two-line confirmation. Tap **Record examples**. That opens a *full-screen recording session* on the live camera — get ready → 3, 2, 1 → recording → **✓ Saved**, then straight on to the next example, with no taps in between. The screen shows one state at a time: the gesture name, `Example 4 of 8`, the countdown or the recording bar, and the verdict. **Pause** and (once the minimum is met) **Finish** are the only controls; retry, replace, delete and start-over live under `•••`.
10. Do the same on the **Prevent accidental triggers** card — its **?** explains it in a line ("Record ordinary movements so MotionKey learns when not to react") and lists what to record: hand resting, scratching your face, reaching for something, no hand in frame. The session asks for a different one each time. **At least 3** (6 recommended), and training will not start without them. See [Minimum dataset](#minimum-dataset) for why.
11. A rejected clip reads **Try again** with the one thing to change — *"Stay in shot for the whole clip."*, *"Keep your whole hand in frame."*, *"Make the movement more distinct."* — and is deleted rather than counted. Back on the list, each card reads `5 of 8 examples` with `Ready ✓` or `2 more needed`.
12. Leave the Server URL at `http://127.0.0.1:8000` — that is the *phone's* loopback, and only step 6 makes it reach your laptop. If you have replugged, rebooted, or restarted adb since step 6, **run `./scripts/connect_pixel.sh` again now** ([why](#the-usb-tunnel-read-this-before-you-tap-build)). Then tap **Build model**. The screen is three steps and one button: **Uploading examples → Training model → Installing on phone**, each a spinner that becomes a tick, and *View details* for the per-class counts and the per-stage summaries. Training takes about a second.
13. When it finishes the screen says **Your gestures are ready** and offers exactly one thing: **Open gesture control**. Tap it. That opens the **Control** landing page — your shortcuts, your recent captures, and one **Start gesture control** button. It does **not** start recognizing, and it does not open the camera ([why](#gesture-control-starts-when-you-say-so)).
14. Tap **Start gesture control**. The screen becomes the camera, and the HUD reads **Getting ready** — *nothing can fire yet*. Lower your hand (or keep it out of frame) for about two seconds until it flashes green and reads **Ready**. Only now can a gesture fire. Then perform your gesture: exactly one action runs. See [What the recognition screen tells you](#what-the-recognition-screen-tells-you).
15. **Try the safe-entry check.** Go **Back**, hold your gesture up in front of the camera, and tap **Start gesture control** again. Nothing fires; the HUD says **Lower your hand**. Lower it, perform the gesture, and exactly one action runs. The same re-arming happens after every interruption — opening Media, dismissing a permission dialog, or switching away from the app and back.
16. **Stop the server (Ctrl-C), turn on airplane mode, and do it again.** Nothing changes — that's the point. Media keeps working too: nothing on that path can reach the network.
17. **Renaming a gesture or repointing its action applies immediately** — the classifier recognizes a *motion*, and the name and action are local metadata it has never seen, so there is nothing to retrain. You get a confirmation (*"hand close" now takes a photo*) and can go straight back to Use. Only a change to the training data — adding or deleting a gesture, recording or removing examples, re-recording one — reads **Gestures changed** with one **Rebuild model** button. There is no dataset to synchronize by hand.
18. Want to start from scratch? **More → Reset everything**, on the Teach screen. One sentence says exactly what goes, counting your captured photos and videos separately because they are the only thing worth having outside MotionKey. Smaller versions exist too: *Re-record* and *Delete gesture* on a card's `•••`, and *Remove installed model* under **More → Advanced** — which is also where the training server URL, the model's size and class table, and the device information live, out of the way of anything a creator does.

**Same Wi-Fi instead of USB:** start the server with
`BIND_HOST=0.0.0.0 ./scripts/serve.sh`, skip step 6, find your laptop's LAN IP
(`ipconfig getifaddr en0` on macOS, `hostname -I` on Linux), and set the Server
URL to `http://<that-ip>:8000`. The server is unauthenticated, so use this only
on a trusted LAN. USB is preferred: it needs no shared network and survives
captive portals and AP isolation.

## The USB tunnel (read this before you tap Build)

If the app says **"Could not reach the server at http://127.0.0.1:8000"** while
`./scripts/serve.sh` is clearly running, this section is the answer. The symptom
points at the server, but the server is almost never the problem.

**`127.0.0.1` on the phone means the phone itself.** Your server is on your
laptop. `adb reverse tcp:8000 tcp:8000` is the only thing that makes the phone's
port 8000 come out of your laptop's port 8000, over the USB cable. Without it
the phone dials its own empty loopback and gets nothing — no matter how healthy
the server is.

**The tunnel is per-session and dies silently.** Re-run
`./scripts/connect_pixel.sh` after any of these; none of them print a warning:

- unplugging or replugging the cable
- rebooting the phone
- `adb kill-server`, an adb version mismatch, or an IDE restarting adb for you
- anything that drops the device out of `adb devices`, even briefly

**Diagnose in this order.** Step 2 is the one that matters — step 1 passes even
when the tunnel is completely absent, which is exactly what makes this confusing:

```bash
# 1. Is the server up? (This proves nothing about the phone.)
curl -s http://127.0.0.1:8000/health          # expect: {"status":"ok",...}

# 2. Does the tunnel exist? Empty output = this is your bug.
adb reverse --list                            # expect: tcp:8000 tcp:8000

# 3. Definitive: can the *phone* reach the server?
adb shell '{ printf "GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n"; sleep 2; } | nc 127.0.0.1 8000'
# expect: HTTP/1.1 200 OK ...   |   "nc: connect: Connection refused" = no tunnel
```

Fix is always the same: `./scripts/connect_pixel.sh`.

Because re-running it is cheap and idempotent (it clears stale tunnels first),
the reliable habit is to run it **every time you sit down to use the app**,
rather than trying to remember whether this session still has one.

## Minimum dataset

| class | minimum | recommended | why |
|---|---|---|---|
| each gesture | **4** recordings | 8 | Below the minimum the model has not seen enough of *your* motion to separate it from the others. |
| **Prevent accidental triggers** | **3** clips | 6 | Not optional. |

The minimum is a gate: training will not run below it. The recommended count is
advice. Cards show **one** number — `5 of 8 examples`, against the recommended
count — plus `Ready` or `Needs 2 more`; a recording session shows `Example 4 of 8`
and nothing else
and never enforced. Both live in `data.py` and are mirrored in
`training/TrainingRequirements.kt`, pinned from both sides.

**Prevent accidental triggers** is the class the model uses to mean "do
nothing" — internally `_background`, a name the interface never shows. The card
has been renamed twice, each time further from the model: "No command" described
the model's output, "Everyday movements" described the data, and neither answered
"why would I spend six recordings on this". Naming the *benefit* does, and the
rationale and the four things to record moved behind the card's own **?**. The
guided session asks for one concrete movement at a time: no hand in frame, hand
resting, scratching your face, reaching for something, adjusting your clothes,
moving naturally.

The everyday minimum is the load-bearing one, and it is enforced in all three
places — the app disables the button, the server answers `400` with the per-class
report, and the trainer refuses outright.

The reason is specific. The trainer pins the everyday-movements class at output index 0
whether or not it has recordings, so a dataset without them used to train
*successfully* into a model whose class 0 had **zero examples**. Such a model
cannot represent "nothing is happening": an empty frame — by far the most common
thing the camera sees — scores as a real gesture at ~1.0 confidence, and the app
fires continuously at an empty room. `test_a_trained_model_calls_an_empty_window_no_command`
and the on-device `anEmptyWindowIsNoCommandAndFiresNothing` pin the fix.

Each training run uploads into its own server-side session and trains from that
directory alone, so the model you install was trained on exactly the recordings
on your phone at that moment — a gesture you renamed or deleted cannot leak in
from a previous run.

## Three destinations: Teach, Control, Media

A persistent bar at the bottom of every non-camera screen, because all three are
things you come back to:

| section | what it is for |
|---|---|
| **Teach** | Create gestures, choose what each one does, record examples, build the model. |
| **Control** | Review your shortcuts, start recognition deliberately, perform gestures, see results. |
| **Media** | Everything your gestures captured: open, play, share, delete. |

**Media is on the bar, not behind a gesture.** It used to be reachable only from
an overflow menu and from a thumbnail that appeared *after* a capture, so the way
to see yesterday's photos was to take a new one. A capture action's result is
half the product; it does not live behind a shortcut.

## Gesture control starts when you say so

Tapping **Open gesture control** opens a landing page — **not** the camera:

```
Gesture control

  Your shortcuts
    hand close  →  Take a photo

  Recent media
    [▶] Video · 0:07 — 17 h ago · 2 captures        [ View all media ]

  Ready — your model is installed. Everything runs on this phone.

  [        Start gesture control        ]
```

The old screen *was* recognition: opening it started classifying immediately. The
camera is bound for the whole life of the Activity, so frames were already
flowing; the sliding window filled from whatever the lens was pointed at, and
about 1.6 s later a confident classifier fired. Anyone who opened the screen
while holding a gesture — exactly what you do when you are checking whether your
gesture works — got an action they never asked for. With *Start or stop video
recording* bound, navigating to a screen started or ended a take.

**The landing page never opens the camera and never fires anything.** It also
refuses to send you into a screen that could not work: with no model installed,
an outdated model, unreadable model metadata, no gestures, or every gesture bound
to an action this build removed, there is no Start button — just the state and
the one thing that fixes it (*Build model*, *Rebuild model*, *Repair gesture
mapping*). `ControlReadinessTest` pins every case.

### The neutral arming sequence

Tapping *Start gesture control* still does not arm it. Everything is thrown away
first — the landmark window, the classifier streak, the debounce, the gesture
latch, the cooldown, the previous class, the HUD state — and then the camera has
to **watch you do nothing** before a single action can run:

```
Gesture control: Getting ready        ● amber
  Getting ready
  Checking the camera — nothing can fire yet.

  ↓  hand out of frame, or classified as everyday movement,
     for 2 consecutive inference windows (~2 s)

Gesture control: Active               ● green
  Gesture control ready
  Show a gesture and it will fire its shortcut.
```

With a hand up, the wording changes to **Lower your hand** rather than *Getting
ready* — telling someone who is holding a gesture that the app is "getting ready"
leaves them holding it.

The same sequence runs again after **every** interruption: entering the screen,
camera and model initialization, returning from Media, returning from a
permission dialog, and the app resuming from the background. Re-arming costs a
disarmed second and removes the whole class of *"it fired when I came back"*
surprises.

The guarantee is a property of `GesturePipeline`, not of how the UI calls it: a
pipeline is **born disarmed**, and while it is disarmed the gate is never offered
a window at all — a `Fire` decision cannot be manufactured. `GestureArmingTest`
pins the rule, `GesturePipelineTest` replays real recorded landmarks through it,
and on-device `openingGestureControlWithAGestureHeldFiresNothing` performs a real
gesture four times over against the real int8 model before arming and asserts
zero actions, then one after lowering the hand.

> **The critical assertion:** opening gesture control can never fire an action by
> itself.

## What the recognition screen tells you

Once armed, the live preview fills the screen with the hand skeleton and the
wrist's motion trail drawn over it. Three bands sit on top of it, and none of
them scrolls:

**Top — controls and the system states.** *Back*, **Stop gesture control**,
*Media*, and pills that are never merged:

```
● Gesture control: Active      ● Video recording: 0:12      ● Offline
```

Gesture recognition and the camera are independent systems. The button says
*Stop gesture control*, never just "Stop": a creator who taps "Stop" expecting
the recording to end and instead loses gesture control has lost the take.

**Middle — nothing.** That is where your hand goes.

**Bottom — a small translucent HUD, and the creator surface.** The HUD is 76dp
tall, dark and see-through, and shows exactly one state at a time with your own
name for the gesture folded into it:

| state | HUD reads |
|---|---|
| **Getting ready** | *Checking the camera — nothing can fire yet.* |
| **Lower your hand** | arming, with a hand still in frame |
| **Gesture control ready** | arming complete; one beat, then `Ready` |
| **Ready** | `Ready` · *Hold your hand up in frame.* |
| **Move hand into frame** | drawn in amber where the skeleton clips the edge |
| **Tracking gesture** | a ring filling while the 1.6 s window collects |
| **Confirming** | `Confirming “Hand close”` with the streak ring (`1/2`, `2/2`) |
| **Recognized** | `“Hand close” recognized` · **Photo 1 captured**, green, pulsing ✓, with vibration + tone |
| **Return to neutral** | the gesture already fired and is still held |
| **Ready for next gesture** | hand down again; the loop closes |

*Lower your hand* (arming) and *Return to neutral* (post-gesture) are worded
differently on purpose. Both want the hand down and they mean opposite things:
one is "nothing has happened and nothing will until you do this", the other is
"you already got your action".

**The HUD never changes size**, and it moves out of the way: when your wrist
drops into the band it occupies, it hops to the top of the frame (with
hysteresis, so it does not flap on the boundary). It replaced a 240dp opaque
card — readable, but a wall across the part of the frame you gesture into.

Confidence is deliberately **not** shown — it lives in the collapsed
**Diagnostics** panel with the top class, gate state, window counts, latency
percentiles, the MediaPipe delegate, the model format and class table, the
server dataset id and the last build's outcome.

**Ordinary movement is not a failure.** Scratching your face leaves the HUD
neutral — *Watching* — and asks nothing of you. Only a genuine near miss (close,
but under the 0.85 firing threshold) gets *Not recognized · Try that once more,
more distinctly.*

One performance of a gesture fires **exactly one** action. Inference windows
overlap, so after firing the gesture latches until a window comes back that isn't
it, with a 1.5 s cooldown as a floor.

**Every session starts clean.** The counts on the creator surface are *this*
session's: `Photos: 0` when you start, even with a hundred captures in Media. A
photo count or a video duration inherited from twenty minutes ago is
indistinguishable on screen from one produced a second ago, which makes the whole
surface useless as evidence. Everything ever captured is one tap away on
**Media**.

## Three actions, each complete on its own

The creator surface under the HUD is what makes the demo evidence rather than a
claim. A line of text saying an action fired is written by the same code that
would write it if nothing had happened; a timer that runs is not.

| action | what you see |
|---|---|
| **Take a photo** | a shutter flash, a thumbnail, `Photos: 2`, and a real `.jpg` you can open, share or delete |
| **Start or stop video recording** | a red dot and a running timer — `Video recording: 0:12` — then `Video saved: 0:12` and a real `.mp4` you can play back |
| **Next teleprompter line** | the script advances by exactly one line: the delivered line dims above, the current line slides up, the next waits below, with a brief **Next line** flag and a progress bar |

An action earns its place by passing three tests: it produces a result you can
open, it needs no other action to have run first, and it can be understood
without explaining a second concept.

**Three actions were removed rather than fixed.** *Previous teleprompter line*
(the mirror of an action that already demonstrates the teleprompter — two of your
three gestures spent on one feature, proving nothing new), *Restart the current
take* (its whole effect was resetting counters you had just watched climb; on
camera that is indistinguishable from the app forgetting what it did), and
**Mark a highlight**, which failed the other two tests: it meant nothing unless a
recording was already rolling, so it could be performed *correctly* and still do
nothing, and understanding it needed four further ideas — a timestamp, its
attachment to a take, its survival on disk, and a player that could navigate to
it — before you got to the point.

**A gesture still bound to a removed action does not silently fire something
else.** That is the one outcome worse than doing nothing: the gesture keeps
working, but as a different shortcut, and no screen says so. It used to fall back
to "Take a photo" on load. Now the card, the shortcut list, and the HUD all read:

> **This action is no longer available.** “Mark a highlight” was removed. Choose
> a new action.
>
> *Your examples and your model are untouched — nothing needs rebuilding.*

**Changing what a gesture does never invalidates the model.** The classifier maps
a landmark sequence to a class index; it has never seen a name or an action id.
Re-pointing a gesture, renaming it, or toggling its haptic and tone are writes to
a local lookup table that apply to the very next recognized gesture — no upload,
no training run, no download. Retraining is required only when the classifier's
inputs change: a gesture added or removed, or examples recorded, deleted or
re-recorded. `DatasetFingerprintTest` pins both directions.

**The teleprompter can be rewound** from the Control screen, between takes —
deliberately not from a gesture, because a shortcut whose whole effect is undoing
what another shortcut just did is the *Restart the current take* mistake again.

## Media

Every capture, newest first, with its kind and how long ago it happened — videos
carry a real poster frame and their duration. Tapping one opens a full-screen
viewer: photos inline, videos in a real player with play/pause, scrubber and
duration, plus Back, Share, Open in… and Delete. An empty library says so as a
next step, not an error.

Captures live inside MotionKey (`files/media`) and are **never written to your
gallery** — the app already asks to watch you through the front camera, and
quietly filling your camera roll on top of that is not a trade you agreed to. The
screen says so in as many words; Share is how one leaves. **No audio is
recorded**, so MotionKey never asks for a microphone.

Nothing in `MediaLibrary` can reach the network — no Android imports, only
`java.io` — so browsing what you captured works in airplane mode. That is
asserted structurally (`readingCapturedMediaNeedsNoNetwork`) as well as by the
full JVM lifecycle suite, which covers capture, listing, survival across a
restart, relative times, deletion and the empty state.

## Model status, in one place

Six states, one line, one button:

| status | what it means | the one action |
|---|---|---|
| **Not trained yet** | Not enough data to build anything. | Record examples |
| **Ready to build** | Every class is past its minimum. | Build model |
| **Building your model** | Upload → train → install, live. | — |
| **Model ready** | Trained on exactly the gestures and examples on the phone. | **Open gesture control** |
| **Model outdated** | You changed something after building. | Rebuild model |
| **Build failed** | With the stage and the server's own reason. | Try again |

Nothing about dataset synchronization or server sessions is exposed as a task —
the session id is diagnostics. A build always opens a fresh server-side dataset,
so a renamed or deleted gesture cannot leak in from a previous run.

## Offline guarantees

Once a model and its `labels.json` are installed, recognition uses no network at
all — with the server stopped, in airplane mode, forever.

This is structural, not a promise: `GesturePipeline` (buffering, normalization,
classification, gating, label resolution, action dispatch) takes an injected
classifier and action sink and holds no HTTP client, URL, or reference to
`ModelStore`. The on-device test `theRecognitionPathHoldsNoNetworkDependency`
asserts by reflection that nothing on that path references `okhttp3`, `java.net`,
or `android.net`. The only network code in the app runs from the training screen,
between takes. While recognizing, the top bar carries a green **Offline** chip. Verified on a
Pixel 4 with the server stopped, airplane mode on and Wi-Fi disabled: the model
loads, recognition runs, actions fire, and the log shows no network activity at
all.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `MotionKey needs Python 3.11` | Install it (`pyenv install 3.11`, `brew install python@3.11`, `apt install python3.11 python3.11-venv`) and re-run `./scripts/setup.sh`, or point at one: `PYTHON=/path/to/python3.11 ./scripts/setup.sh`. |
| `Package 'motionkey-trainer' requires a different Python` | You're installing with the wrong interpreter. Use `./scripts/setup.sh`; don't `pip install` by hand. |
| TensorFlow won't install / no matching distribution | Almost always a non-3.11 Python or a 32-bit/unsupported platform. Check `trainer/.venv/bin/python --version`. Delete `trainer/.venv` and re-run setup. |
| `MotionKey needs JDK 17 or newer` | `export JAVA_HOME=/path/to/jdk-17` (Temurin: <https://adoptium.net>), or in Android Studio set Gradle JDK to 17. |
| Gradle fails on `sdk.dir` / SDK not found | Create `android/local.properties` with `sdk.dir=/absolute/path/to/Android/sdk`, or export `ANDROID_HOME`. |
| `Could not download the MediaPipe Hand Landmarker model` | Network or proxy issue. Re-run the build, or fetch it manually — the error prints the exact `curl` command. |
| `adb: no devices/emulators found` | Data-capable cable, Developer options → USB debugging ON, accept the "Allow USB debugging?" prompt, then `adb devices`. |
| App says **`Could not reach the server at http://127.0.0.1:8000`** — but `serve.sh` *is* running | Missing `adb reverse` tunnel, ~always. Run `./scripts/connect_pixel.sh`. Don't trust `curl` on your laptop here — it returns `200` even with no tunnel at all. See [The USB tunnel](#the-usb-tunnel-read-this-before-you-tap-build). |
| It worked earlier today, now it can't connect | The tunnel dropped (replug, reboot, adb restart). `adb reverse --list` prints nothing; `./scripts/connect_pixel.sh` restores it. |
| App says `Upload failed` / a stage shows an error + retry | If the message names a connection problem, see the two rows above. Otherwise it's the server's own words — check the `serve.sh` terminal. |
| `CLEARTEXT communication not permitted` | You're on a release build. Use the debug APK — cleartext HTTP is enabled only there, on purpose. |
| App says **"No model yet"** | Record your examples, then **Build model** → **Build and install model**. |
| Use mode warns about a **sample model** | That is the bundled one, trained on synthetic motion — not yours. Build yours. |
| Status says **"Model outdated"** | You edited a gesture or its recordings after building. Tap **Rebuild model**. |
| Gestures disappear when you reopen the app | Fixed. `GestureRegistry` parsed its saved JSON with a regex Android's ICU engine rejects (`\{[^}]*}` — the unescaped `}`), the tolerant `runCatching` swallowed it, and every slot was silently lost on launch. Both braces are escaped, a load failure is now reported on screen, and `GestureRegistryDeviceTest` round-trips it on a real device. |
| `labels.json is format ... this build needs ...` | Model trained by an older trainer. Retrain and fetch again. |
| Renamed or deleted a gesture | Nothing to do. Each build trains on a fresh server-side session containing only what is on your phone now. |
| **Build and install model** is greyed out | The readiness card above it lists exactly which class is short and by how many. |
| Recognition never fires | The screen names the reason — read it. Most often *Not recognized* (record more examples of that gesture) or *Lower your hand* (return to neutral between repetitions). |
| Fires constantly at an empty room | That model was trained without enough **Prevent accidental triggers** clips. Record at least 3 and rebuild; current builds refuse to train without them. |
| A recording keeps being rejected | The verdict names the cause: *hand left the frame*, *too few usable frames*, *hand partly outside the frame*, *movement was not detected clearly*. The framing chip over the preview tells you the same thing *before* the countdown. |
| `“…” has no action` on screen | That gesture is bound to an action this build cannot perform — most often one of the two that were removed for not being demonstrable (*Previous teleprompter line*, *Restart the current take*). The message names it. Pick a new action on the gesture card; **no rebuild needed.** |

## Repository layout

| path | what |
|---|---|
| [`scripts/`](scripts/) | `setup.sh`, `serve.sh`, `connect_pixel.sh`, `check_env.sh` |
| [`trainer/`](trainer/) | Python: sequencing, normalization, augmentation, model, training CLI, int8 PTQ + LiteRT export, benchmark |
| [`server/`](server/) | FastAPI: per-run training sessions, gesture registration, demo upload, readiness, train trigger, model download |
| [`android/`](android/) | Kotlin app: CameraX + MediaPipe capture, landmark overlay, offline recognition, gesture→action dispatch |
| [`benchmarks/`](benchmarks/) | Benchmark scripts + committed results (the only source of numbers quoted here) |
| [`docs/`](docs/) | Architecture notes, demo video script |
| [`.github/`](.github/) | CI and dependency-update configuration |

## Validate / benchmark

| what | how | result file |
|---|---|---|
| Trainer tests (106 passing, 2 expected failures) | `./scripts/setup.sh` or `cd trainer && .venv/bin/python -m pytest -q` | — |
| Android JVM tests (465 per build variant) | `cd android && ./gradlew test` | — |
| Android on-device tests (23) — real int8 model, real recorded landmarks, real dispatcher, safe entry + re-arming, every action offline, media survival, registry round trip | `cd android && ./gradlew connectedDebugAndroidTest` | — |
| Full pipeline, no phone | `./benchmarks/run_host_pipeline.sh [label]` | `benchmarks/results/<label>/results.md` |
| Training time on Arm64 | same script on a GCP Axion `c4a` instance | `benchmarks/results/arm64-axion/train_report.json` |
| Classifier latency on the Pixel (fp32 vs int8, XNNPACK on/off) | `./benchmarks/run_device_latency.sh` | `benchmarks/results/device/latency.md` |
| End-to-end pipeline latency on the Pixel | `./benchmarks/run_device_pipeline.sh` | `benchmarks/results/device/latency-pipeline.md` |

Committed results (dev host, synthetic demos — regenerate with the scripts; see [`benchmarks/results/host-synthetic/results.md`](benchmarks/results/host-synthetic/results.md)):

| metric | fp32 | int8 | change |
|---|---|---|---|
| classifier size | 116.9 KiB | 39.7 KiB | **2.9× smaller** |
| holdout accuracy | 1.0000 | 1.0000 | none lost |
| host classifier latency p50 | 0.005 ms | 0.002 ms | 2.5× faster |
| training time | 0.79 s | — | full personalization loop in about a second |

Measured on the Pixel (see [`benchmarks/results/device/latency.md`](benchmarks/results/device/latency.md) — Pixel 4, Android 13, arm64-v8a):

| model | XNNPACK | classifier p50 | p95 |
|---|---|---|---|
| fp32 | on | 0.146 ms | 2.512 ms |
| fp32 | off | 0.164 ms | 0.190 ms |
| **int8** | **on** | **0.141 ms** | **0.159 ms** |
| int8 | off | 0.151 ms | 0.173 ms |

int8 + XNNPACK is the fastest *and* the steadiest — its p95 is 16× tighter than fp32+XNNPACK, which matters more than the median for a gesture that must not feel laggy. All four are ~2000× under the 333 ms stride, which is the real point: **the classifier is not the bottleneck.** MediaPipe is. End-to-end camera → landmarks → classifier on the same phone is p50 **82.5 ms**, p95 144.5 ms ([`latency-pipeline.md`](benchmarks/results/device/latency-pipeline.md)) — that file records what was in front of the camera, because MediaPipe's cost differs sharply between tracking a hand and re-running palm detection on an empty frame.

Quantization's latency win depends on the ISA — on Arm, XNNPACK/KleidiAI int8 kernels beat fp32; on older x86 hosts fp32 can win. That's why the device scripts exist: **on-device latency is measured on the Pixel, never extrapolated.** The classifier is also the cheap half — MediaPipe dominates per-frame cost, which is what `run_device_pipeline.sh` reports.

## Known limitations

- **One hand, one person, three custom gestures + everyday movements, front camera, clear indoor lighting.** Enforced in the app, server, and trainer rather than hidden.
- **The gesture set is fixed at build time.** Adding or renaming a gesture means recording its examples and running **Build and install model** again; there is no incremental update. The app detects this itself and asks you to rebuild.
- **Photos are captured from the analysis stream, so they are 480×640 on a Pixel 4.** CameraX guarantees `Preview` + `ImageAnalysis` + `VideoCapture` at hardware level LIMITED; a fourth use case (`ImageCapture`) needs LEVEL_3, and the Pixel 4's *front* camera reports LIMITED. Rather than ship a binding that throws on the reviewer's phone, "Take a photo" saves the frame MediaPipe is already given — which also means it works *during* a recording. Video is unaffected and records at 720p. Raising photo resolution means raising the analysis resolution, which costs MediaPipe latency; that trade has not been made.
- **The creator surface is a stand-in for a real camera app, not a pretence at being one.** The captures are real files you can open, play, share and delete, but there is no editing, no gallery management, and the teleprompter script is fixed demo copy. The point is that the gesture → action binding drives something observable and inspectable, end to end, offline.
- **Arming costs about two seconds at the start of every session** and after every interruption — including switching away from the app and back. That is the deliberate trade for "opening gesture control can never fire an action by itself"; the alternative was a screen that started a video recording because you navigated to it while your hand was up.
- **The action catalog is closed at three.** A gesture saved against a removed action fires nothing and says so rather than being silently re-pointed, but repairing it is a manual step per gesture (one tap, no rebuild).
- **The framing advice cannot warn about a second hand in shot.** MediaPipe is configured for one hand (`numHands = 1`) because looking for a second one re-runs palm detection on every frame and roughly doubles the dominant cost in the pipeline. Lighting, distance, partial-hand and no-hand advice are all live; "only one hand should be visible" is a documented scope limit instead.
- **Recognition needs the app in the foreground.** It runs on the Activity lifecycle with `FLAG_KEEP_SCREEN_ON`, not a foreground service; the preview has to be visible for the user to frame themselves ([rationale](docs/architecture.md)).
- **The bundled fallback model is trained on synthetic data** — an articulated stick figure, not a hand. It exists for smoke tests and benchmarks; real recognition needs your own demos.
- **The confidence and debounce constants (0.85, 2 windows, 1.5 s) are not yet tuned against real-world false-trigger rates.** They are conservative defaults; the numbers behind them come from replayed recordings, not a field study.
- **The server is synchronous, single-user, and unauthenticated** (a judge runs it locally). It binds to loopback by default; LAN access must be explicitly enabled with `BIND_HOST=0.0.0.0` and should only be used on a trusted network. It keeps every training session on disk; `DELETE /sessions/{id}` is the only cleanup.
- **Arm64 cloud training time is not yet measured.** `benchmarks/results/arm64-axion/` is still outstanding — the committed training numbers are from an Arm64 dev host, labelled as such.

## Contributing and security

Contributions are welcome; start with [CONTRIBUTING.md](CONTRIBUTING.md). Please
read [SECURITY.md](SECURITY.md) before running the unauthenticated training
service anywhere beyond your own machine.

## License

[MIT](LICENSE).
