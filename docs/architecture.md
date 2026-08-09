# MotionKey architecture notes

## The split

**Cloud (Arm64) = personalization. Edge (Pixel) = always-on private inference.**

Training a personalized model needs iteration speed and a full framework —
that runs on an Arm64 cloud instance (GCP Axion). Recognition needs to run
continuously with low latency, no connectivity, and no privacy exposure —
that runs on the phone, CPU-only, via MediaPipe Hand Landmarker plus LiteRT +
XNNPACK (which picks up Arm-optimized KleidiAI kernels).

The interaction model is **hand gestures performed in front of a stationary
phone**: the phone sits on a tripod and watches the creator, who is several feet
away with their hands full. Nothing about the phone's own motion is used.

**There is no gesture vocabulary anywhere in the system.** The user invents up
to three gestures, names them, and chooses what each one triggers. Those choices
are the only source of gesture names; every layer below treats a class as an
integer plus a row of metadata it carries but never interprets.

## Data path

1. **Capture** (`android/.../capture/HandLandmarkAnalyzer.kt`): CameraX
   `ImageAnalysis` (front camera, 4:3, `KEEP_ONLY_LATEST`) hands each frame to
   MediaPipe Hand Landmarker in `RunningMode.VIDEO` (`numHands = 1`), which
   tracks the hand between frames instead of re-running palm detection every
   time. The frame is rotated upright and mirrored first, so landmark
   coordinates match what the user sees in the preview and "swipe left" means
   the direction they see themselves move.
2. **Frame format** (`inference/LandmarkFormat.kt` ↔ `trainer/.../data.py`):
   64 channels per frame — a presence flag plus 21 landmarks × (x, y, z). `x` is
   multiplied by the frame aspect ratio so a unit means the same distance on
   both axes. Frames with no detected hand are written as zero rows with
   `present = 0`: a dropped detection is signal for the no-command class, not a
   gap to be papered over.
3. **Record** (`capture/LandmarkRecorder.kt`): CSV
   `t,present,x0,y0,z0,...,x20,y20,z20`, t in seconds. A demo where a hand was
   visible in under 40% of frames is rejected in the UI rather than uploaded.
4. **Open a session** (`training/BuildPipeline.kt` → `POST /sessions`): every
   *Build and install model* starts a fresh, empty server-side dataset and
   quotes its id for the rest of the run. A training run therefore sees exactly
   the demos that run uploaded — never a class the user has since renamed or
   deleted, and never a previous run's leftovers.
5. **Declare** (`gestures/GestureRegistry.kt` →
   `POST /sessions/{id}/gestures/{name}`): the user's display name is slugified
   into a machine-safe class name and sent with the chosen action id. The server
   stores it as `<gesture>/gesture.json` next to that gesture's demos, so a
   gesture directory is self-describing.
6. **Upload** (`server/app.py`): `POST /sessions/{id}/demos/{gesture}`, one
   directory per gesture; `_background` holds the no-command clips. The header of
   every uploaded CSV is checked against the trainer's, so a stale recording
   cannot silently poison a training run. Names are validated here too: reserved
   names are refused and the fourth custom gesture is refused.
7. **Gate on readiness** (`data.dataset_readiness` ↔
   `training/TrainingReadiness.kt`): every class must meet its minimum — 4 demos
   per gesture, 3 no-command clips — before training may start. Checked in the
   app (to disable the button and say what is missing), in the server
   (`POST /sessions/{id}/train` answers 400 with the per-class report), and in
   the trainer itself. **This is not a nicety.** `build_label_map` pins the
   no-command class at index 0 whether or not it has demos, so a dataset with no
   no-command clips used to train "successfully" into a model whose class 0 had
   zero examples — one that scores an empty frame as a real gesture at ~1.0
   confidence and fires continuously.
8. **Train** (`trainer/motionkey_trainer/`): resample to a uniform 15 fps grid →
   24-frame sequences (1.6 s), stride 5 (~333 ms) → normalize each sequence →
   augment → standardize → small 1D-CNN (~29k params, no BatchNorm) with the
   no-command class at index 0.
9. **Compress** (`quantize.py`): post-training int8 quantization with a
   representative dataset; float32 in/out tensors so the app feeds plain floats.
   Export via `model.export()` + `from_saved_model` (the `from_keras_model` path
   has crashed the TF converter on Keras 3 models).
10. **Deploy**: `GET /sessions/{id}/model` (+ `/labels`) → app-private storage.
   Both are staged to temporary files and installed only once both have arrived
   and the labels parse: a model paired with the previous run's class table would
   fire the *wrong* action rather than fail loudly. `GET /model/latest` still
   serves whichever session trained most recently, for a manual curl flow.
   `labels.json` carries fps, sequence length, stride, channel count, and the
   normalization mean/std, so preprocessing on-device is identical to training —
   plus the **class table** (see below). It also carries a `format` marker; the
   app refuses a model whose format it does not speak instead of feeding it
   garbage.
11. **Recognize** (`inference/GesturePipeline.kt`, driven by
   `RecognitionEngine.kt`): landmark frames land in a fixed-rate ring buffer;
   every stride the sequence is normalized, standardized and classified. The
   winning index is looked up in the class table to get the user's name and
   action. Trigger = same class wins twice consecutively at ≥0.85 confidence;
   the gesture then *latches* until a window comes back that is not it, and a
   1.5 s cooldown floors the rate. The latch is what makes one performance equal
   exactly one action: inference windows overlap, so a single gesture produces a
   run of confident windows.

   All the decision-making lives in `GesturePipeline`, which takes an injected
   classifier and action sink and has no Android dependencies — that is what lets
   `GesturePipelineTest` replay real recorded landmark CSVs through the exact
   production logic on the JVM, and `RecognitionPipelineInstrumentedTest` do the
   same on-device against the real int8 model.

   Every window ends in a `RecognitionStatus`, including every reason a
   confident prediction did *not* fire (cooldown, still held, no action mapping,
   hand partly out of frame, …). "Confident prediction, nothing happens, no
   explanation" is the state that makes the app feel broken, so it is not
   representable.

## The class table

`labels.json` is the contract that lets user-invented gestures work without any
layer hardcoding them:

```json
"classes": [
  {"index": 0, "name": "_background",  "display_name": "Everyday movements", "action": null},
  {"index": 1, "name": "banana_twist", "display_name": "Banana twist",   "action": "TOGGLE_RECORDING"},
  {"index": 2, "name": "q",            "display_name": "Q",              "action": "TELEPROMPTER_NEXT"}
]
```

- `index` is the model's output neuron. `data.save_metadata` refuses to write a
  table whose indices are not `0..n-1`, because a gap would silently mislabel
  every prediction after it.
- `name` is the slug used for directories and training. `display_name` is what
  the user typed and what the app shows.
- `action` is an opaque id. The trainer and the server pass it through untouched;
  only `CreatorAction` on the phone knows what it means, so adding an action
  needs no change outside the app. An action a build does not recognize degrades
  to a visible "no action" rather than crashing.
- The no-command class is always index 0, always named `_background`, and always
  has a null action. It is system-managed: recorded like a gesture, but it is
  never one of the user's three slots. `_background` is the *wire* name and never
  appears in the interface — the user sees **Everyday movements**
  (`BACKGROUND_DISPLAY_NAME`, mirrored in `data.py` and `GestureRegistry.kt`),
  because "No command" described the model's output rather than the user's task
  and left people with no idea what to record.

## Why the pieces are shaped this way

- **Sequence-level normalization, not per-frame.** Position, distance, and
  framing invariance come from translating by the *mean wrist position over the
  window* and dividing by the *mean hand size over the window*. Normalizing each
  frame by its own wrist would also remove the hand's travel, turning a swipe
  into a constant sequence — so dynamic gestures would become invisible.
  `trainer/tests/test_data.py` and `LandmarkNormalizerTest.kt` assert both
  halves of this (invariance *and* motion preservation) and pin a shared numeric
  fixture so the two implementations cannot drift apart.
- **No mirroring in augmentation.** Jitter, global scale, global shift, and time
  shift are all camera-plausible. A horizontal flip is not: it would turn
  a leftward gesture into a rightward one.
- **1.6 s / 24 frames at 15 fps.** Hand gestures take 0.5–1.5 s; 15 fps is
  comfortably within what MediaPipe sustains on a Pixel 4 CPU, and a 333 ms
  stride keeps time-to-trigger under ~0.7 s including the two-hit debounce.
- **Presence as a channel.** "No hand in frame" is the most common no-command
  state, and it is free to represent.
- **No-command class at index 0.** The trainer always puts it there, so the
  device side can gate on a constant regardless of what the user named their
  own gestures.
- **Names validated in three places, for three reasons.** `GestureRegistry`
  rejects duplicates and reserved names so the user gets an inline message;
  `data.validate_gesture_name` rejects them again so a hand-assembled dataset
  cannot produce an ambiguous class; the server rejects them a third time
  because it is the one component that outlives any single client. The rules are
  the same, and both regexes are documented as mirrors of each other.
- **Slugs, not raw names, on disk.** The user types "Banana twist"; directories,
  the label map, and the class name use `banana_twist`. Slugification is ASCII
  only, so a name with accents still yields a directory name the trainer accepts.
- **int8 PTQ, not pruning/distillation.** One clean, measurable optimization
  with a before/after story (size + latency + accuracy), matching the judging
  criteria. Others only if time allows.
- **Camera on the Activity lifecycle, not a foreground service.** The IMU
  version used a foreground service so recognition could run with the screen
  off. A camera cannot: the preview has to be visible for the user to know what
  the phone sees and to frame themselves, CameraX binds to a `LifecycleOwner`,
  and a camera-type foreground service would need surface plumbing between
  service and Activity for no user-visible benefit in the tripod scenario.
  Recognition therefore runs while the app is in the foreground, with
  `FLAG_KEEP_SCREEN_ON`. Offline behaviour is unchanged — that never depended on
  the service.
- **Classification on the analysis thread.** MediaPipe costs ~20-30 ms per
  frame; the classifier costs ~1 ms. Running both on CameraX's analysis executor
  keeps the main thread free, back-pressures naturally
  (`KEEP_ONLY_LATEST` drops frames instead of queueing them), and avoids a
  second thread's races. Start/stop take a lock so the interpreter is never
  closed mid-inference.

## Three sections, six pages (and why the camera is bound to the Activity)

`ui/Navigation.kt` has two levels. `NavSection` is the persistent bar —
**Teach · Control · Media** — and `Screen` is the six full-screen pages inside
it, each with one job: **Gestures** (the list — names, actions,
`5 of 8 examples`), **Record** (a guided session on the live camera), **Build**
(upload → train → install), **Control** (the gesture-control landing page — no
camera, no recognition), **Use** (active recognition), **Media** (the grid and
viewer).

Two rules make the bar safe. `Screen.headOf` maps a section to its landing page
and can never return `USE`, so tapping a tab cannot start recognition; and
`ScreenStructureTest` pins that `screen = Screen.USE` is assigned from exactly one
place in the whole UI package — the *Start gesture control* button. Media is on
the bar because a capture action's result is half the product: it used to be
reachable only from an overflow menu and from a thumbnail that appeared *after* a
capture, so the way to see yesterday's photos was to take a new one.

It was one long scrolling page with the camera as the first child, then two modes
sharing a permanently large preview above a short scrolling control panel. Both
shapes made the app hard to use for the same reason: the thing you had to *decide*
was squeezed under the thing you had to *watch*, so setup was read four lines at a
time while the preview took half the screen during jobs that had nothing to do
with it. So:

- **The `PreviewView` and the CameraX binding belong to the Activity**
  (`capture/CameraSession.kt`), not to a composable. A composable-owned binding
  tears the camera down and brings it back up on every navigation — half a second
  of black, twice a demo. The binding is still to *this Activity's* lifecycle,
  which is why MotionKey needs no foreground service.
- **The preview is placed by a single composable, mounted at all times**, at the
  back of the root `Box`. Screens that do not show the camera (`Screen.opaque`)
  draw over it. Two rules, both learned by breaking them:
  - Two call sites — one per screen — crash on the first switch: the shared view
    is added to the new `AndroidView` before the old one releases it ("The
    specified child already has a parent").
  - Mounting the preview *conditionally* is worse, because it fails silently.
    CameraX cannot configure a capture session until every attached use case
    supplies a surface, and `PreviewView` supplies one only once it is in the view
    hierarchy. Opening the app on the gesture list left `Preview` surfaceless:

    ```
    E/Camera2CameraImpl: Unable to configure camera 1, timeout!
    TimeoutException: Cannot complete surfaceList within 5000
    ```

    `ImageAnalysis` shares that session, so it delivered **zero frames** for the
    rest of the process — and attaching the surface later did not bring the
    session back. Every recording came out "Retry: no frames captured" from a
    camera that was open the whole time. Covered by `NavigationTest` and
    `ScreenStructureTest`.
- **Nothing scrolls over the camera.** `RecordScreen` and `UseScreen` have no
  scroll regions at all; their controls are pinned top and bottom. A control that
  can be scrolled away is a control the user cannot reach from across the room.
  The other pages have exactly one scroll region each and no nested ones. Those
  two are also the only pages without the nav bar: a bar over a live preview
  covers the frame the user is gesturing into and offers a one-tap exit from a
  session that has state to lose.
- **The overlay fits the frame into the pane** (`ui/FrameFit.kt`) instead of
  multiplying by the pane's width and height, which is only correct while the pane
  happens to be the frame's shape. It was, by accident, and would have skewed the
  skeleton the moment recognition got a differently shaped pane.
- **Frame-rate state is read in the smallest composable that needs it**, and
  anything derived from the filesystem sits behind a `remember` keyed on a
  revision counter. Landmark frames arrive 15-20 times a second; a `listFiles()`
  in the recomposition path is 15-20 disk walks a second.

## Recognition is asked for, and then armed

Two guards stand between "the user opened Control" and "an action ran", and they
are separate on purpose.

**The landing page.** `Screen.CONTROL` shows the shortcuts, the model's state and
the recent captures, with the camera off and nothing classifying. Recognition
begins only when the user taps *Start gesture control*, which is the sole
assignment of `Screen.USE` anywhere in the UI. `training/ControlReadiness.kt`
refuses to offer that button at all when the destination could not work — no
model, an outdated model, unreadable metadata, no gestures, or every gesture
bound to an action this build removed — and names the one thing that fixes it
instead. A camera screen the user cannot act on is a screen with nothing on it.

**The neutral arming sequence.** `inference/GestureArming.kt` sits *in front of*
`GestureGate`. After `GesturePipeline.arm()` clears everything — the landmark
window, the streak, the latch, the cooldown, the near-miss run, the result holds
— nothing can dispatch until the camera observes `NEUTRAL_WINDOWS = 2`
consecutive neutral inference windows: no hand in frame, or a window the model
calls everyday movement. While disarmed the gate is **never offered a window at
all**, so a `Fire` decision cannot be manufactured; the guarantee is a property of
the pipeline rather than a hope about how the UI calls it.

The bug this removes was structural. The camera is bound for the whole life of
the Activity, so landmark frames are always flowing. The recognition screen used
to construct its pipeline the moment it appeared; the sliding window filled from
whatever the lens was pointed at, and ~1.6 s later a confident classifier fired.
Opening the screen while holding a gesture — precisely what someone does when
checking whether their gesture works — performed an action nobody asked for, and
with a recording gesture bound that is a take started by *navigating*. Every
other entry had the same shape: back from the media viewer, back from the
permission dialog, back from the background.

`RecognitionEngine.arm()` is therefore called on entry to `Screen.USE`, on
`ON_PAUSE` and `ON_RESUME`, and on the camera-permission result; leaving the
screen stops the engine outright, so every re-entry is a fresh sequence. It is
cheap and idempotent, so the right call is always "arm again" rather than
reasoning about whether this particular interruption needed it.

Keep the two guards separate. The gate holds state that must *survive* a gesture
(the latch, the cooldown); arming holds state that must be *destroyed* on every
entry. Merging them would put both in one object, and there is deliberately no way
to arm except by serving the sequence — a "force armed" escape hatch is how this
would erode one convenient caller at a time.

One subtlety worth keeping: a window with **no hand anywhere in it** is offered to
the gate as the no-command class, and "anywhere in it" is counted in grid slots
(`absentSlots >= sequenceFrames`), not from the frame that happened to arrive when
the window was classified. Keying it on the current frame looks equivalent and is
not — plenty of gestures end with the hand leaving the shot, so the classifying
frame is often empty while the window itself is the gesture. That version threw
away the tail of every such performance, and one of the bundled model's own
gestures stopped firing entirely.

## The recognition HUD

`RecognitionStatus` exposes two rendered lines — `primary` (the state, with the
user's own name for the gesture folded in) and `secondary` (what the action did,
or what to do next) — composed from four structured fields (`title`, `gesture`,
`result`, `guidance`) that the tests assert against.

`ui/RecognitionHud.kt` draws them in a **76dp translucent bar** over the live
preview. It replaced a 240dp opaque card. That card fixed the right problem — it
used to wrap its content, growing on "recognized" and shrinking on "ready", so
the screen jumped every couple of seconds while being read — but it fixed it by
becoming a wall across the part of the frame a creator gestures into. The HUD
keeps the fixed size and the single primary message, and gives the frame back.

`ui/HudPlacement.kt` keeps it off the hand: when the wrist drops below `EVICT`
(0.62 of frame height) the HUD hops to the top, and it only returns once the
wrist is above `RETURN` (0.50). The gap is deliberate — a single threshold makes
the HUD oscillate every frame while a wrist hovers on the line, which is worse
than being covered. Its *size* never changes, only which end it is pinned to.

Verified on a Pixel 4 by comparing two genuinely different states: the primary
line occupied 1437-1506 and the secondary 1512-1556 in both.

## Two systems, stated separately

Gesture recognition and the creator surface are independent. Recognition can be
running while the camera is idle; a take can be rolling while recognition is
stopped. The recognition screen says both — `Gesture control: Active` and
`Video recording: 0:12` — and the button is **Stop gesture control**, never
"Stop", because the other stoppable thing on that screen is the recording and
confusing the two costs a take. While arming, the first pill reads
`Gesture control: Getting ready` rather than `Active`: saying "Active" during the
one window where nothing can fire is the pill contradicting the HUD directly
above it, and the user would believe the pill. `CreatorStudio.recordingLabel` speaks only about the
camera, and `CreatorStudioTest` asserts it never mentions gestures or
recognition.

## Recording as a session, not a clip

`capture/CaptureSession.kt` is an immutable state machine — get ready → recording
→ verdict → next example — and `capture/CaptureDriver.kt` owns only its timing and
its files. Every transition is a pure function, so `CaptureSessionTest` and
`CaptureDriverTest` walk whole sessions (accepted, rejected, retried, replaced,
paused, stopped early, finished at the recommended count) on the JVM with no
camera and no clock.

Two checks sit either side of a clip, and both are pure:

- `FramingCheck` turns one landmark frame plus a frame-brightness estimate into
  advice *before* the shutter — no hand, too dark, partly out of frame, too far,
  too close, ready. It advises and never gates: a user about to perform a gesture
  is not holding their hand up during "get ready", so blocking capture on framing
  would deadlock the honest case.
- `ClipCheck` judges the finished clip from statistics the recorder measured while
  writing it, and every rejection names one specific cause. Everyday-movement
  clips are judged far more loosely on purpose — a hand out of frame, resting, or
  half-visible is exactly what that class is *for*. A rejected clip is deleted
  before the user is told about it, so it can never reach training or the counts.

## Knowing the model is out of date

`training/DatasetFingerprint.kt` digests the gesture slots (name, display name,
action id) together with the file names of every recording. A completed build
records that fingerprint next to the installed model; the app compares it against
the dataset on disk to get `NONE` / `BUNDLED` / `CURRENT` / `OUTDATED`.

This closes the one hole where recognition could look like it was working while
being wrong: the installed model classifying against examples the user has since
replaced. Outdated shows a banner and one **Rebuild model** button — there is no
dataset for the user to reconcile by hand.

The digest covers **training inputs only**: class names and the recordings in
each. It deliberately excludes the display name, the action id and the
haptic/sound preferences, and it used to include the first two — so re-pointing a
gesture from "Take a photo" to "Next teleprompter line" marked the model outdated and
sent the user through upload → train → download to change a string in a lookup
table. The classifier maps a landmark sequence to a class index and has never
seen either field. What fires is resolved per trigger by
`inference/GestureBindings.kt` from the user's `GestureRegistry` slots, with
`labels.json` as the fallback for classes this phone has no slot for. A rename or
a re-point is in force on the very next gesture, with recognition still running.

`GestureSlot.name` is frozen at creation for the same reason: it is the directory
the recordings live in and the class name the model trains under. Re-deriving it
on every rename moved the recordings and changed the trained class name, which
made a typo fix a retraining event.

## Three actions, each complete on its own

Every entry in `CreatorAction` used to be a `TODO` branch that vibrated and
logged, which made two different actions indistinguishable from each other and
from nothing happening. Counters fixed that, but only halfway: a photo count that
climbs with no photo behind it proves the *binding* works, not the action.

Membership in the catalog now takes three tests, all of them:

1. **The evidence outlives the process.** The two capture actions write real files
   through the `MediaController` seam (`media/CameraMediaController.kt`), and the
   Media destination lets the user open the result.
2. **It needs no other action to have run first.** Every action can be the very
   first thing a user performs — pinned by
   `CreatorStudioTest.no action depends on another one having run first`.
3. **It can be understood without explaining a second concept.**

`actions/CreatorStudio.kt` stays pure — it decides *whether* to capture and owns
what the screen draws, so every decision is a JVM test with a fake controller.
`ActionOutcome.Performed.label` carries what the action *did* ("Recording
started", "Photo 1 captured") rather than what was requested.

Three actions were removed rather than fixed: *Previous teleprompter line* (the
mirror of one that already demonstrates the teleprompter), *Restart the current
take* (its whole effect was resetting counters the user had just watched climb,
which on camera looks like the app forgetting what it did), and **Mark a
highlight**, which failed tests 2 and 3. It meant nothing unless a recording was
already rolling, so a user could perform the gesture *correctly* and get nothing;
and it could not be explained without four further ideas — a timestamp, its
attachment to a take, its survival on disk, and a player that navigates to it.
With three gestures to spend, one of them buying a feature you cannot see without
performing a different gesture first is the wrong trade. `requiresRecording` went
with it, so there is no precondition anywhere in the catalog.

A slot bound to a removed action resolves to **no action at all**, never to a
substitute. `GestureSlot.action` is nullable and the slot keeps its
`storedActionId` verbatim; `GestureRegistry` used to rewrite an unknown id to
`TAKE_PHOTO` on load, which is the one outcome worse than doing nothing — the
gesture kept firing, but a different shortcut, with nothing on screen saying so.
Every surface now reads "This action is no longer available." and offers *Choose
a new action*, which needs no rebuild.

Gesture control draws only the sections the configured actions can reach
(`actions/CreatorSections.kt`), and `CreatorStudio.retain` clears the state
behind anything hidden — hiding without clearing is how a take duration from a
re-pointed recording gesture survives on screen looking current. There is exactly
one section per action and no section without one, which is why the old
`CreatorSections.warning` is gone: the only unworkable configuration it could
name was a highlight gesture with nothing to attach a highlight to.

`CreatorStudio.reset()` runs on every *Start gesture control*, so the counts are
one session's. A photo count inherited from twenty minutes ago is
indistinguishable on screen from one produced a second ago, which makes the
surface useless as evidence; everything ever captured is on the Media
destination.

## Known limitations (deliberate hackathon scope)

- One hand, one person, three custom gestures (plus no-command), front camera,
  clear indoor lighting.
- Server is synchronous and single-user; no auth (judge runs it locally).
- Photos come from the analysis stream (480×640 on a Pixel 4), because
  `Preview` + `ImageAnalysis` + `VideoCapture` + `ImageCapture` is four
  concurrent use cases and CameraX only guarantees that at hardware LEVEL_3 —
  the Pixel 4's front camera is LIMITED. Video records at 720p and is unaffected.
- No audio is recorded, so the app never requests `RECORD_AUDIO`. Captures stay
  in app-private storage and are never written to the device gallery; Share is
  the only way one leaves.
- The server keeps every training session's dataset on disk. Nothing prunes them;
  `DELETE /sessions/{id}` is the only cleanup, and a long-running instance will
  accumulate them.
- Synthetic data (`synthesize.py`) validates the pipeline, not gesture quality:
  the synthetic hand is an articulated stick figure, not a hand.
- The bundled fallback model is trained on that synthetic data, so it is for
  smoke tests and benchmarks — real recognition needs your own demos.
