"""MotionKey server: accept labeled hand-gesture demos, train, and serve the model.

Deliberately minimal (hackathon rule: a judge must run this in minutes):
    uvicorn app:app --reload

Run it from the trainer's virtualenv so it can import and invoke the trainer:
    ./scripts/serve.sh

Demos are CSVs of MediaPipe hand landmarks recorded by the app — see
``trainer/motionkey_trainer/data.py`` for the format. Uploads are validated
against that header so a stale recording cannot poison a training run.

Gesture names are whatever the user typed on the phone. The server stores each
one's display name and action next to its demos and never interprets either.

**Datasets are scoped to a training session.** Every build starts with
``POST /sessions``, uploads into ``storage/sessions/<id>/demos/``, and trains
from that directory alone. Nothing merges across sessions, so a renamed
gesture, a deleted gesture, or yesterday's leftovers can never end up in today's
model. The flat ``/model/latest`` endpoints serve whichever session trained most
recently, which is what a manual curl flow wants.
"""

from __future__ import annotations

import json
import platform
import shutil
import subprocess
import sys
import uuid
from datetime import UTC, datetime
from pathlib import Path

from fastapi import Body, FastAPI, HTTPException, UploadFile
from fastapi.responses import FileResponse

try:
    from motionkey_trainer.data import (
        BACKGROUND_LABEL,
        CSV_HEADER,
        MAX_CUSTOM_GESTURES,
        MIN_DEMOS_PER_GESTURE,
        MIN_NO_COMMAND_DEMOS,
        RECOMMENDED_DEMOS_PER_GESTURE,
        RECOMMENDED_NO_COMMAND_DEMOS,
        dataset_readiness,
        save_gesture_meta,
        validate_gesture_name,
    )
except ImportError as err:  # pragma: no cover - setup guard
    raise SystemExit(
        f"the MotionKey trainer is not importable ({err}).\n"
        "Start the server with ./scripts/serve.sh, which uses trainer/.venv."
    ) from err

app = FastAPI(title="MotionKey server")

STORAGE = Path(__file__).parent / "storage"
SESSIONS = STORAGE / "sessions"
LATEST = STORAGE / "latest.json"


# --------------------------------------------------------------------------- #
# Sessions
# --------------------------------------------------------------------------- #


def _session_dir(session: str) -> Path:
    """Resolve a session id to its directory, refusing anything path-shaped.

    The id reaches us from a phone, so it is treated as untrusted input: only
    the hex-and-dash shape ``POST /sessions`` hands out is accepted, which rules
    out ``..`` traversal without needing to reason about symlinks.
    """
    if not session or not all(c.isalnum() or c == "-" for c in session) or len(session) > 64:
        raise HTTPException(400, f"invalid session id {session!r}")
    path = SESSIONS / session
    if not path.is_dir():
        raise HTTPException(404, f"unknown training session {session!r} — POST /sessions first")
    return path


def _demos_dir(session: str) -> Path:
    return _session_dir(session) / "demos"


def _model_dir(session: str) -> Path:
    return _session_dir(session) / "model"


@app.post("/sessions")
def create_session() -> dict:
    """Start a fresh, empty training dataset and return its id.

    A session is the unit of "the dataset for this training run". The app
    creates one per *Build and install model*, so a run can never pick up demos
    from a class the user has since renamed or deleted.
    """
    session = uuid.uuid4().hex[:16]
    (SESSIONS / session / "demos").mkdir(parents=True, exist_ok=True)
    (SESSIONS / session / "session.json").write_text(
        json.dumps({"session": session, "created": datetime.now(UTC).isoformat()}, indent=2)
    )
    return {"session": session, "created": True}


@app.get("/sessions")
def list_sessions() -> dict:
    if not SESSIONS.exists():
        return {"sessions": []}
    out = []
    for d in sorted(SESSIONS.iterdir()):
        if not d.is_dir():
            continue
        meta = json.loads((d / "session.json").read_text()) if (d / "session.json").exists() else {}
        out.append(
            {
                **meta,
                "session": d.name,
                "trained": (d / "model" / "model_int8.tflite").exists(),
                "classes": sorted(p.name for p in (d / "demos").iterdir() if p.is_dir())
                if (d / "demos").is_dir()
                else [],
            }
        )
    return {"sessions": out, "latest_trained": _latest_session()}


@app.delete("/sessions/{session}")
def delete_session(session: str) -> dict:
    shutil.rmtree(_session_dir(session))
    return {"status": "deleted", "session": session}


# --------------------------------------------------------------------------- #
# Gestures + demos, always inside a session
# --------------------------------------------------------------------------- #


def _check_gesture(demos: Path, gesture: str, *, creating: bool) -> None:
    """Reject unusable or reserved names, and cap the number of custom gestures.

    ``_background`` is the system-managed no-command class: always accepted,
    never counted against the cap, and it carries no user metadata.
    """
    if gesture == BACKGROUND_LABEL:
        return
    try:
        validate_gesture_name(gesture)
    except ValueError as err:
        raise HTTPException(400, str(err)) from err
    existing = [d.name for d in demos.iterdir() if d.is_dir()] if demos.is_dir() else []
    custom = len([n for n in existing if n != BACKGROUND_LABEL])
    if creating and gesture not in existing and custom >= MAX_CUSTOM_GESTURES:
        raise HTTPException(
            400,
            f"this version supports {MAX_CUSTOM_GESTURES} custom gestures "
            f"({', '.join(sorted(existing))} already registered in this session).",
        )


@app.post("/sessions/{session}/gestures/{gesture}")
def register_gesture(
    session: str,
    gesture: str,
    # FastAPI declares request bodies as call-valued defaults; that is the
    # framework contract, not the accidental shared default B008 warns about.
    body: dict = Body(default_factory=dict),  # noqa: B008
) -> dict:
    """Declare a user-created gesture: its display name and the action it fires.

    Idempotent, so the app can re-send it whenever the user edits a slot. The
    action string is opaque here — only the app knows what it means.
    """
    demos = _demos_dir(session)
    _check_gesture(demos, gesture, creating=True)
    if gesture == BACKGROUND_LABEL:
        raise HTTPException(400, f"{BACKGROUND_LABEL} is system-managed and takes no metadata")
    display_name = str(body.get("display_name") or gesture.replace("_", " ")).strip()
    action = str(body.get("action") or "UNMAPPED").strip()
    if not display_name:
        raise HTTPException(400, "display_name must not be empty")
    save_gesture_meta(demos / gesture, display_name=display_name, action=action)
    return {"gesture": gesture, "display_name": display_name, "action": action}


@app.post("/sessions/{session}/demos/{gesture}")
async def upload_demos(session: str, gesture: str, files: list[UploadFile]) -> dict:
    """Upload demo CSVs for a gesture (use `_background` for no-command clips)."""
    demos = _demos_dir(session)
    _check_gesture(demos, gesture, creating=True)
    gdir = demos / gesture
    gdir.mkdir(parents=True, exist_ok=True)
    saved = []
    for f in files:
        body = await f.read()
        header = body.split(b"\n", 1)[0].decode("utf-8", "replace").strip()
        if header != CSV_HEADER:
            raise HTTPException(
                400,
                f"{f.filename}: not a hand-landmark recording. "
                f"Expected header '{CSV_HEADER[:40]}...', got '{header[:40]}...'",
            )
        existing = len(list(gdir.glob("demo_*.csv")))
        dest = gdir / f"demo_{existing:03d}.csv"
        dest.write_bytes(body)
        saved.append(dest.name)
    return {
        "gesture": gesture,
        "saved": saved,
        "total_demos": len(list(gdir.glob("*.csv"))),
    }


@app.get("/sessions/{session}/readiness")
def readiness(session: str) -> dict:
    """Per-class demo counts against their minimums — is this dataset trainable?"""
    return {"session": session, **dataset_readiness(_demos_dir(session))}


@app.post("/sessions/{session}/train")
def train(session: str) -> dict:
    """Train + quantize from this session's demos alone. Synchronous — seconds at this size."""
    demos, model = _demos_dir(session), _model_dir(session)
    report = dataset_readiness(demos)
    if not report["ready"]:
        # 400, not 500: the dataset is the problem and the user can fix it.
        raise HTTPException(400, {"error": "dataset is not ready", **report})
    model.mkdir(parents=True, exist_ok=True)
    for module, extra in [
        ("motionkey_trainer.train", ["--data", str(demos), "--out", str(model)]),
        ("motionkey_trainer.quantize", ["--model", str(model)]),
    ]:
        # check=False: a non-zero exit is expected (a dataset the trainer
        # rejects), and its stderr is what the app shows the user.
        proc = subprocess.run(
            [sys.executable, "-m", module, *extra],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode != 0:
            raise HTTPException(500, f"{module} failed:\n{proc.stderr[-2000:]}")
    reports = {
        name: json.loads((model / f"{name}_report.json").read_text())
        for name in ("train", "quantize")
    }
    LATEST.write_text(json.dumps({"session": session}, indent=2))
    return {"status": "trained", "session": session, **reports}


@app.get("/sessions/{session}/model")
def session_model(session: str) -> FileResponse:
    path = _model_dir(session) / "model_int8.tflite"
    if not path.exists():
        raise HTTPException(404, f"session {session} has no trained model yet")
    return FileResponse(path, media_type="application/octet-stream", filename=path.name)


@app.get("/sessions/{session}/labels")
def session_labels(session: str) -> FileResponse:
    path = _model_dir(session) / "labels.json"
    if not path.exists():
        raise HTTPException(404, f"session {session} has no trained model yet")
    return FileResponse(path, media_type="application/json", filename=path.name)


# --------------------------------------------------------------------------- #
# Convenience: whichever session trained most recently
# --------------------------------------------------------------------------- #


def _latest_session() -> str | None:
    if not LATEST.exists():
        return None
    session = json.loads(LATEST.read_text()).get("session")
    return session if session and (SESSIONS / session).is_dir() else None


def _latest_file(name: str) -> FileResponse:
    session = _latest_session()
    if not session:
        raise HTTPException(404, "nothing trained yet — POST /sessions then /sessions/{id}/train")
    path = SESSIONS / session / "model" / name
    if not path.exists():
        raise HTTPException(404, f"{name} missing for session {session}")
    return FileResponse(path, filename=name)


@app.get("/model/latest")
def model_latest() -> FileResponse:
    return _latest_file("model_int8.tflite")


@app.get("/model/labels")
def model_labels() -> FileResponse:
    return _latest_file("labels.json")


@app.get("/health")
def health() -> dict:
    return {
        "status": "ok",
        "machine": platform.machine(),
        "python": sys.version.split()[0],
        "min_demos_per_gesture": MIN_DEMOS_PER_GESTURE,
        "min_no_command_demos": MIN_NO_COMMAND_DEMOS,
        "recommended_demos_per_gesture": RECOMMENDED_DEMOS_PER_GESTURE,
        "recommended_no_command_demos": RECOMMENDED_NO_COMMAND_DEMOS,
        "max_custom_gestures": MAX_CUSTOM_GESTURES,
        "latest_trained_session": _latest_session(),
    }
