"""通常生成時の累積記録の保持と機能分類を検査する。"""
import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("generator", HERE / "generate-beta-inventory-board-data.py")
generator = importlib.util.module_from_spec(spec)
spec.loader.exec_module(generator)


class BoardGenerationTest(unittest.TestCase):
    def test_normal_generation_preserves_all_resident_records(self):
        canonical = json.loads((HERE.parent / "evidence/CMP-261015-1510/resident-overlay.json").read_text(encoding="utf-8"))
        with patch.dict("os.environ", {"B0_INCLUDE_LOCAL_OVERLAY": "false"}):
            data = generator.build_data()
        self.assertEqual(data["b0RunOverlay"], canonical)
        self.assertEqual({f["key"] for f in data["features"]}, set(data["decisions"]["features"]))
        self.assertEqual({c["key"] for c in data["capabilities"]}, set(data["decisions"]["capabilities"]))

    def test_local_preview_requires_opt_in_and_falls_back_to_canonical(self):
        canonical = json.loads(generator.B0_RESIDENT_PATH.read_text(encoding="utf-8"))
        with TemporaryDirectory() as tmp, patch.object(generator, "B0_LOCAL_DIR", Path(tmp)):
            with patch.dict("os.environ", {"B0_INCLUDE_LOCAL_OVERLAY": "true"}):
                self.assertEqual(generator.load_run_overlay(), canonical)
                run = {"runId": "local-preview"}
                (Path(tmp) / "run-preview.json").write_text(json.dumps(run), encoding="utf-8")
                self.assertEqual(generator.load_run_overlay(), run)
            with patch.dict("os.environ", {"B0_INCLUDE_LOCAL_OVERLAY": "false"}):
                self.assertEqual(generator.load_run_overlay(), canonical)

    def test_board_and_canonical_overlay_stay_in_sync(self):
        source = generator.OUTPUT_PATH.read_text(encoding="utf-8")
        board = json.loads(source.removeprefix("window.BETA_INVENTORY_DATA = ").strip().removesuffix(";"))
        self.assertEqual(board["b0RunOverlay"], json.loads(generator.B0_RESIDENT_PATH.read_text(encoding="utf-8")))

    def test_escaped_pipe_in_title_and_evidence_does_not_shift_columns(self):
        row = r"| CMP-261207-0919 | `teams\|organizations` | P3 未着手 | なし | A\|B | C\|D | 末尾 |"
        [campaign] = generator.parse_campaigns(row)
        self.assertEqual(campaign["title"], "`teams|organizations`")
        self.assertEqual(campaign["taskPriority"], "P3")
        self.assertEqual(campaign["statusLabel"], "P3 未着手")
        self.assertEqual(campaign["blocker"], "なし")
        self.assertEqual(campaign["acceptance"], ["A|B"])
        self.assertEqual(campaign["prs"], ["C|D"])
        self.assertEqual(campaign["refs"], ["末尾"])

    def test_missing_parent_decision_is_rejected(self):
        decisions = json.loads(generator.DECISIONS_PATH.read_text(encoding="utf-8"))
        decisions["features"].pop("extended-scope", None)
        with patch.object(generator, "DECISIONS_PATH") as path:
            path.read_text.return_value = json.dumps(decisions)
            with self.assertRaisesRegex(SystemExit, "Phase 2分類"):
                generator.build_data()


if __name__ == "__main__":
    unittest.main()
