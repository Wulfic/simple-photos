"""
AI accuracy validation: face detection + object classification.

Uploads real photographs (faces + common objects) and verifies the AI pipeline
correctly identifies them. Uses SCRFD for face detection and MobileNetV2 for
object classification.

Success criteria: both face detection and object classification must reach
95% accuracy across the test dataset.
"""

import os
import sys
import time

import pytest

sys.path.insert(0, os.path.dirname(__file__))
from helpers import APIClient, wait_for_server

TEST_DATA = os.path.join(os.path.dirname(__file__), "test_data")
FACE_DIR = os.path.join(TEST_DATA, "ai_faces")
OBJ_DIR = os.path.join(TEST_DATA, "ai_objects")
REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODEL_DIR = os.path.join(REPO_ROOT, "server", "models")

# ── Test data manifests ──────────────────────────────────────────────

# Each face photo should produce at least 1 face detection.
FACE_PHOTOS = [
    "face_01_woman.jpg",
    "face_02_man.jpg",
    "face_03_woman.jpg",
    "face_04_man.jpg",
    "face_05_woman.jpg",
    "face_06_man.jpg",
    "face_07_woman.jpg",
    "face_08_man.jpg",
    "face_09_woman.jpg",
    "face_10_man.jpg",
]

# Object photos: filename → set of acceptable category matches.
# The classifier might assign any of these labels due to ImageNet mapping.
OBJECT_PHOTOS = {
    "obj_dog.jpg": {"dog"},
    "obj_cat.jpg": {"cat"},
    "obj_car.jpg": {"vehicle"},
    "obj_food.jpg": {"food"},
    "obj_flower.jpg": {"plant", "flower"},
    "obj_bird.jpg": {"bird"},
    "obj_building.jpg": {"building", "landscape"},
    "obj_laptop.jpg": {"electronics"},
    "obj_horse.jpg": {"horse", "animal"},
    "obj_elephant.jpg": {"elephant", "animal"},
    "obj_sports.jpg": {"sports"},
    "obj_landscape.jpg": {"landscape"},
    "obj_bear.jpg": {"bear", "animal", "wild animal"},
    "obj_boat.jpg": {"vehicle", "landscape", "person"},
    "obj_guitar.jpg": {"music"},
}

TARGET_ACCURACY = 0.95


# ── Fixtures ─────────────────────────────────────────────────────────

@pytest.fixture(scope="module")
def ai_server(server_binary, tmp_path_factory):
    """Start a server with AI enabled and high throughput config."""
    import signal
    import socket
    import subprocess

    if os.environ.get("E2E_PRIMARY_URL"):
        pytest.skip(
            "AI accuracy tests need their own server with custom AI config "
            "(model_dir, photos_per_minute, confidence thresholds). They "
            "cannot run against an external server fixture. Unset "
            "E2E_PRIMARY_URL to run them."
        )

    # AI accuracy tests are meaningless without real ONNX models. If the
    # model directory is empty, fail loudly with the fix instructions
    # instead of silently passing on heuristic ghosts (todo P1-4).
    if not os.path.isdir(MODEL_DIR) or not any(
        f.endswith(".onnx") for f in os.listdir(MODEL_DIR)
    ):
        pytest.fail(
            f"AI accuracy tests require ONNX models in {MODEL_DIR}. "
            f"Run scripts/fetch_ai_models.sh (or download SCRFD + ArcFace + "
            f"MobileNetV2 manually) before running this suite."
        )

    tmpdir = str(tmp_path_factory.mktemp("ai_accuracy"))

    # Find a free port
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]

    db_path = os.path.join(tmpdir, "db", "simple-photos.db")
    storage_root = os.path.join(tmpdir, "storage")
    config_path = os.path.join(tmpdir, "config.toml")
    log_path = os.path.join(tmpdir, "server.log")

    os.makedirs(os.path.join(tmpdir, "db"), exist_ok=True)
    os.makedirs(storage_root, exist_ok=True)

    # Write config with AI enabled, fast processing.
    # Escape backslashes so raw Windows paths parse as TOML basic strings.
    db_path_cfg = db_path.replace("\\", "\\\\")
    storage_root_cfg = storage_root.replace("\\", "\\\\")
    model_dir_cfg = MODEL_DIR.replace("\\", "\\\\")
    config = f"""
[server]
host = "127.0.0.1"
port = {port}
base_url = "http://127.0.0.1:{port}"
trust_proxy = true
discovery_port = 0

[database]
path = "{db_path_cfg}"
max_connections = 8

[storage]
root = "{storage_root_cfg}"
default_quota_bytes = 0
max_blob_size_bytes = 104857600

[auth]
jwt_secret = "e2e_test_jwt_secret_must_be_at_least_32_characters_long_for_security"
access_token_ttl_secs = 86400
refresh_token_ttl_days = 30
allow_registration = true
bcrypt_cost = 4

[web]
static_root = ""

[backup]

[tls]
enabled = false

[scan]
auto_scan_interval_secs = 0

[ai]
enabled = true
batch_size = 50
photos_per_minute = 600
face_confidence = 0.5
object_confidence = 0.3
quality = "high"
model_dir = "{model_dir_cfg}"
"""
    with open(config_path, "w") as f:
        f.write(config)

    base_url = f"http://127.0.0.1:{port}"
    log_file = open(log_path, "w")
    env = {
        **os.environ,
        "SIMPLE_PHOTOS_CONFIG": config_path,
        "RUST_LOG": "info,simple_photos_server::ai=debug",
    }
    proc = subprocess.Popen(
        [server_binary],
        env=env,
        stdout=log_file,
        stderr=subprocess.STDOUT,
        cwd=tmpdir,
    )

    try:
        wait_for_server(base_url, timeout=60)
    except TimeoutError:
        proc.kill()
        proc.wait()
        log_file.close()
        with open(log_path) as f:
            print(f"\n=== AI server logs ===\n{f.read()}\n=== end ===")
        raise

    yield {
        "base_url": base_url,
        "process": proc,
        "log_path": log_path,
        "log_file": log_file,
        "storage_root": storage_root,
        "tmpdir": tmpdir,
    }

    proc.send_signal(signal.SIGTERM)
    try:
        proc.wait(timeout=10)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()
    log_file.close()


@pytest.fixture(scope="module")
def ai_client(ai_server):
    """Admin client for the AI-enabled server."""
    client = APIClient(ai_server["base_url"])
    # Setup admin user and login
    client.setup_init("aiadmin", "AiAdminPass123!")
    client.login("aiadmin", "AiAdminPass123!")
    return client


# ── Helpers ──────────────────────────────────────────────────────────

def upload_real_photo(client: APIClient, filepath: str, filename: str) -> dict:
    """Upload a real photo file from disk."""
    with open(filepath, "rb") as f:
        content = f.read()
    return client.upload_photo(filename=filename, content=content)


def wait_for_ai_processing(client: APIClient, expected_count: int,
                            timeout: float = 180.0):
    """Wait until AI has processed the expected number of photos."""
    deadline = time.time() + timeout
    processed = 0
    while time.time() < deadline:
        try:
            status = client.ai_status()
            processed = status.get("photos_processed", 0)
            pending = status.get("photos_pending", 0)
            if processed >= expected_count:
                return status
            if processed > 0:
                print(f"    AI progress: {processed}/{expected_count} "
                      f"(pending: {pending})", end="\r")
        except Exception:
            pass
        time.sleep(3)
    raise TimeoutError(
        f"AI processing did not complete within {timeout}s. "
        f"Processed: {processed}/{expected_count}"
    )


# ── Tests ────────────────────────────────────────────────────────────

class TestAiAccuracy:
    """Validate face detection and object classification accuracy."""

    def test_upload_face_photos(self, ai_client):
        """Upload all face test photos."""
        photo_ids = []
        for filename in FACE_PHOTOS:
            path = os.path.join(FACE_DIR, filename)
            assert os.path.exists(path), f"Missing test photo: {path}"
            result = upload_real_photo(ai_client, path, filename)
            photo_ids.append(result["photo_id"])
            print(f"  Uploaded {filename} → {result['photo_id']}")
        # Store for later tests
        TestAiAccuracy._face_photo_ids = photo_ids

    def test_upload_object_photos(self, ai_client):
        """Upload all object test photos."""
        photo_ids = {}
        for filename in OBJECT_PHOTOS:
            path = os.path.join(OBJ_DIR, filename)
            assert os.path.exists(path), f"Missing test photo: {path}"
            result = upload_real_photo(ai_client, path, filename)
            photo_ids[filename] = result["photo_id"]
            print(f"  Uploaded {filename} → {result['photo_id']}")
        TestAiAccuracy._object_photo_ids = photo_ids

    def test_enable_ai_and_trigger_processing(self, ai_client):
        """Enable AI and trigger reprocessing of all uploaded photos."""
        # Enable AI for this user
        r = ai_client.ai_toggle(True)
        assert r.status_code in (200, 204)

        total = len(FACE_PHOTOS) + len(OBJECT_PHOTOS)
        print(f"\n  Waiting for AI to process {total} photos "
              f"(30s startup delay + inference)...")
        status = wait_for_ai_processing(ai_client, total, timeout=360)
        print(f"  AI processing complete: {status}")

    @staticmethod
    def _portrait_faces(ai_client, timeout=90):
        """photo_id -> its detected faces, once every detected face has a person.

        Reads each photo's own faces (GET /ai/photos/{id}/faces). The People
        list is the wrong probe: it shows only people seen in >= 2 photos, and
        ten different people photographed once each are, correctly, ten
        one-photo people (N8). Clustering runs on its own throttle after the
        detection pass, hence the wait for person ids.
        """
        face_ids = getattr(TestAiAccuracy, "_face_photo_ids", [])
        deadline = time.time() + timeout
        while True:
            faces = {pid: ai_client.ai_list_photo_faces(pid) for pid in face_ids}
            unplaced = [f for fs in faces.values() for f in fs if f.get("cluster_id") is None]
            if not unplaced or time.time() > deadline:
                return faces
            time.sleep(3)

    def test_face_detection_accuracy(self, ai_client, ai_server):
        """Verify SCRFD detects faces in all face portrait photos."""
        face_ids = getattr(TestAiAccuracy, "_face_photo_ids", [])
        faces = self._portrait_faces(ai_client)
        detected = 0
        missed = []
        for i, photo_id in enumerate(face_ids):
            if faces.get(photo_id):
                detected += 1
                print(f"    ✓ {FACE_PHOTOS[i]}: {len(faces[photo_id])} face(s)")
            else:
                missed.append(FACE_PHOTOS[i])
                print(f"    ✗ {FACE_PHOTOS[i]}: NO face detected")

        accuracy = detected / len(face_ids) if face_ids else 0
        print(f"\n  Face detection accuracy: {detected}/{len(face_ids)} = {accuracy:.1%}")

        if accuracy < TARGET_ACCURACY:
            with open(ai_server["log_path"], encoding="utf-8", errors="replace") as f:
                logs = f.read()
            ai_lines = [l for l in logs.split("\n")
                        if "face" in l.lower() or "scrfd" in l.lower() or "model" in l.lower()]
            print(f"\n  === Face server logs ({len(ai_lines)} lines) ===")
            for line in ai_lines[-50:]:
                print(f"    {line}")

        assert accuracy >= TARGET_ACCURACY, (
            f"Face detection accuracy {accuracy:.1%} < {TARGET_ACCURACY:.0%} target. "
            f"Missed: {missed}"
        )

    def test_object_classification_accuracy(self, ai_client, ai_server):
        """Verify MobileNetV2 classifies objects correctly."""
        obj_classes = ai_client.ai_list_object_classes()
        print(f"\n  Object classes detected: {len(obj_classes)}")
        for cls in obj_classes:
            print(f"    {cls.get('class_name')}: {cls.get('photo_count', '?')} photos "
                  f"(avg_conf={cls.get('avg_confidence', 0):.3f})")

        # Build mapping: photo_id → set of detected class names
        photo_detections = {}
        for cls in obj_classes:
            class_name = cls["class_name"]
            try:
                photos = ai_client.ai_list_object_photos(class_name)
                for p in photos:
                    pid = p.get("photo_id") or p.get("id")
                    if pid:
                        photo_detections.setdefault(pid, set()).add(class_name)
            except Exception as e:
                print(f"    Warning: could not list photos for class {class_name}: {e}")

        obj_ids = getattr(TestAiAccuracy, "_object_photo_ids", {})
        correct = 0
        missed = []
        for filename, expected_categories in OBJECT_PHOTOS.items():
            photo_id = obj_ids.get(filename)
            if not photo_id:
                missed.append(filename)
                print(f"    ✗ {filename}: photo not uploaded")
                continue

            detected = photo_detections.get(photo_id, set())
            # Check if any detected class matches any expected category
            match = bool(detected & expected_categories)
            if match:
                correct += 1
                matched = detected & expected_categories
                print(f"    ✓ {filename}: detected {detected} "
                      f"(matched: {matched})")
            else:
                missed.append(filename)
                print(f"    ✗ {filename}: detected {detected}, "
                      f"expected any of {expected_categories}")

        accuracy = correct / len(OBJECT_PHOTOS) if OBJECT_PHOTOS else 0
        print(f"\n  Object classification accuracy: {correct}/{len(OBJECT_PHOTOS)} "
              f"= {accuracy:.1%}")

        if missed:
            print(f"  Missed/wrong objects: {missed}")

        # Dump server logs on failure for debugging
        if accuracy < TARGET_ACCURACY:
            with open(ai_server["log_path"], encoding="utf-8", errors="replace") as f:
                logs = f.read()
            ai_lines = [l for l in logs.split("\n")
                       if "object" in l.lower() or "mobilenet" in l.lower()
                       or "classif" in l.lower() or "model" in l.lower()]
            print(f"\n  === Object detection server logs ({len(ai_lines)} lines) ===")
            for line in ai_lines[-50:]:
                print(f"    {line}")

        assert accuracy >= TARGET_ACCURACY, (
            f"Object classification accuracy {accuracy:.1%} < {TARGET_ACCURACY:.0%} target. "
            f"Missed: {missed}"
        )

    def test_face_embeddings_distinct(self, ai_client):
        """Ten different people must not be lumped together (N8 merge bug).

        Each portrait's most confident face must have a person, and the ten
        portraits must land in at least 8 different people (a look-alike pair
        or two is tolerated; the old chaining put strangers together).
        """
        faces = self._portrait_faces(ai_client)
        people = []
        for pid, fs in faces.items():
            if not fs:
                continue
            best = max(fs, key=lambda f: f.get("confidence", 0))
            assert best.get("cluster_id") is not None, f"face on {pid} never got a person"
            people.append(best["cluster_id"])
        distinct = len(set(people))
        print(f"\n  {len(people)} portraits -> {distinct} people: {sorted(people)}")
        assert len(people) >= 8, f"only {len(people)} portraits had a face"
        assert distinct >= 8, f"{len(people)} different people collapsed into {distinct}"
        assert max(people.count(p) for p in set(people)) <= 2, (
            f"three or more strangers share one person: {sorted(people)}"
        )

    def test_people_repair_dry_run_apply_undo(self, ai_client):
        """POST /ai/faces/recluster (N8c): dry run by default, apply only with
        the dry run's count, undo by batch id."""
        before = {pid: [f.get("cluster_id") for f in fs]
                  for pid, fs in self._portrait_faces(ai_client).items()}

        r = ai_client.post("/api/ai/faces/recluster", json_data={})
        assert r.status_code == 200, r.text
        plan = r.json()
        assert plan["dry_run"] is True and plan["batch_id"] is None
        s = plan["summary"]
        assert s["faces"] >= 10 and s["keep_named"] is True
        changed = s["changed"]

        r = ai_client.post("/api/ai/faces/recluster", json_data={"dry_run": False})
        assert r.status_code == 400, f"apply without a count must refuse: {r.status_code}"
        r = ai_client.post("/api/ai/faces/recluster",
                           json_data={"dry_run": False, "expect_changed": changed + 1})
        assert r.status_code == 409, f"apply with a wrong count must refuse: {r.status_code}"

        r = ai_client.post("/api/ai/faces/recluster",
                           json_data={"dry_run": False, "expect_changed": changed})
        assert r.status_code == 200, r.text
        batch = r.json()["batch_id"]
        assert batch

        r = ai_client.post("/api/ai/faces/recluster/undo",
                           json_data={"batch_id": batch, "dry_run": False})
        assert r.status_code == 200, r.text
        assert r.json()["restored"] == changed
        after = {pid: [f.get("cluster_id") for f in fs]
                 for pid, fs in self._portrait_faces(ai_client).items()}
        assert after == before, "undo did not restore every face's person"
        r = ai_client.post("/api/ai/faces/recluster/undo",
                           json_data={"batch_id": batch, "dry_run": False})
        assert r.status_code == 404, "a batch must not undo twice"

    def test_summary(self, ai_client):
        """Print a final summary of all AI capabilities."""
        clusters = ai_client.ai_list_face_clusters()
        obj_classes = ai_client.ai_list_object_classes()

        print("\n" + "=" * 60)
        print("  AI ACCURACY TEST SUMMARY")
        print("=" * 60)
        print(f"  Face clusters: {len(clusters)}")
        print(f"  Object classes: {len(obj_classes)}")
        for cls in sorted(obj_classes, key=lambda c: c.get("photo_count", 0), reverse=True):
            print(f"    - {cls['class_name']}: {cls.get('photo_count', 0)} photos")
        print("=" * 60)
