import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


MODULE_PATH = Path(__file__).with_name("formal_android_evidence.py")
SPEC = importlib.util.spec_from_file_location("formal_android_evidence", MODULE_PATH)
evidence = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(evidence)


class FormalEvidenceTests(unittest.TestCase):
    def marker(self, **overrides):
        result = {
            "testRunId": "run-123-attempt1-api26",
            "githubRunId": "123",
            "runAttempt": "1",
            "headSha": "abc123",
            "apiLevel": "26",
            "stage": "prepare",
            "accountId": "formal-portfolio-run-123-attempt1-api26",
            "pid": 81,
            "processStartTicks": "321",
            "bootId": "boot-a",
            "commitRevision": 2,
            "inputSequence": 2,
            "executionGeneration": 1,
            "cashBalanceJpy": "1000000",
            "lots": [],
            "settlementEventIds": [],
            "pendingOrders": [],
            "halted": False,
        }
        result.update(overrides)
        return result

    def test_marker_accepts_exact_run_and_rejects_old_run(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "marker.json"
            path.write_text(json.dumps(self.marker()), encoding="utf-8")
            accepted = evidence.validate_marker(path, "run-123-attempt1-api26", "26", "prepare", "formal-portfolio-run-123-attempt1-api26")
            self.assertEqual(81, accepted["pid"])
            with self.assertRaisesRegex(ValueError, "testRunId mismatch"):
                evidence.validate_marker(path, "run-999-attempt1-api26", "26", "prepare", "formal-portfolio-run-123-attempt1-api26")

    def test_marker_missing_and_wrong_stage_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            missing = Path(directory) / "absent.json"
            with self.assertRaises(FileNotFoundError):
                evidence.validate_marker(missing, "run-123-attempt1-api26", "26", "prepare", "account")
            path = Path(directory) / "old.json"
            path.write_text(json.dumps(self.marker(stage="restart")), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "stage mismatch"):
                evidence.validate_marker(path, "run-123-attempt1-api26", "26", "prepare", "formal-portfolio-run-123-attempt1-api26")

    def test_probe_failures_are_classified_without_confusing_missing_marker_and_adb(self):
        self.assertEqual("marker_missing", evidence.classify_marker_probe("device", 1, "No such file or directory"))
        self.assertEqual("marker_missing", evidence.classify_marker_probe("device", 0, "cat: No such file or directory"))
        self.assertEqual("marker_missing", evidence.classify_marker_probe("device", 0, ""))
        self.assertEqual("marker_query_failure", evidence.classify_marker_probe("device", 1, "run-as permission denied"))
        self.assertEqual("marker_query_failure", evidence.classify_marker_probe("device", 0, "Permission denied"))
        self.assertEqual("marker_query_timeout", evidence.classify_marker_probe("device", 124, ""))
        self.assertEqual("emulator_offline", evidence.classify_marker_probe("offline", 1, "device offline"))
        self.assertEqual("adb_communication_failure", evidence.classify_marker_probe("", 1, "cannot connect to daemon"))
        self.assertEqual("marker_available", evidence.classify_marker_probe("device", 0, '{"testRunId":"current"}'))

    def test_instrumentation_outcomes_distinguish_timeout_offline_failure_and_unreached_test(self):
        passing = "INSTRUMENTATION_STATUS: test=test\nINSTRUMENTATION_CODE: -1\nOK (1 test)"
        self.assertEqual("instrumentation_success", evidence.classify_instrumentation("device", 0, passing))
        self.assertEqual("instrumentation_timeout", evidence.classify_instrumentation("device", 124, ""))
        self.assertEqual("emulator_offline", evidence.classify_instrumentation("offline", 1, ""))
        self.assertEqual("adb_communication_failure", evidence.classify_instrumentation("", 1, ""))
        self.assertEqual("instrumentation_failure", evidence.classify_instrumentation("device", 0, "INSTRUMENTATION_FAILED: test"))
        self.assertEqual("instrumentation_marker_unreached", evidence.classify_instrumentation("device", 0, "Error: could not start instrumentation"))

    def test_android_pid_detection_uses_header_column_not_first_field(self):
        process_list = "USER PID PPID NAME\n5627 81 1 com.marketlab:worker\nrunner 5627 1 com.yrika819.marketlab\n"
        self.assertTrue(evidence.process_list_contains_pid(process_list, 5627))
        self.assertFalse(evidence.process_list_contains_pid(process_list, 9999))
        with self.assertRaisesRegex(ValueError, "no PID header"):
            evidence.process_list_contains_pid("USER PROCESS\nrunner app\n", 5627)

    def test_stage_log_binds_identity_and_rejects_duplicates(self):
        with tempfile.TemporaryDirectory() as directory:
            summary = Path(directory) / "stages.json"
            marker = self.marker()
            context = {key: marker[key] for key in ("testRunId", "githubRunId", "runAttempt", "headSha", "apiLevel")}
            evidence.append_stage(summary, context, marker, "PASS", {"serial": "emulator-5554"})
            document = json.loads(summary.read_text(encoding="utf-8"))
            self.assertEqual("PASS", document["stages"][0]["hostStatus"])
            self.assertEqual("emulator-5554", document["stages"][0]["host"]["serial"])
            with self.assertRaisesRegex(ValueError, "duplicate stage"):
                evidence.append_stage(summary, context, marker, "PASS")
            changed_context = {**context, "headSha": "different"}
            with self.assertRaisesRegex(ValueError, "headSha differs"):
                evidence.append_stage(summary, changed_context, marker, "PASS")

    def test_connected_xml_requires_only_the_five_host_methods_to_skip(self):
        with tempfile.TemporaryDirectory() as directory:
            xml = Path(directory) / "tests.xml"
            skipped = "".join(f'<testcase name="{name}"><skipped/></testcase>' for name in sorted(evidence.HOST_ONLY_METHODS))
            executed = "".join(f'<testcase name="{name}"/>' for name in sorted(evidence.REQUIRED_CONNECTED_METHODS))
            total = len(evidence.REQUIRED_CONNECTED_METHODS) + len(evidence.HOST_ONLY_METHODS)
            xml.write_text(f'<testsuite tests="{total}" failures="0" errors="0" skipped="{len(evidence.HOST_ONLY_METHODS)}">{executed}{skipped}</testsuite>', encoding="utf-8")
            result = evidence.summarize_xml([xml])
            self.assertEqual(total, result["tests"])
            self.assertEqual(sorted(evidence.REQUIRED_CONNECTED_METHODS), result["executedCases"])

    def test_connected_xml_rejects_extra_skipped_test(self):
        with tempfile.TemporaryDirectory() as directory:
            xml = Path(directory) / "tests.xml"
            skipped = "".join(f'<testcase name="{name}"><skipped/></testcase>' for name in sorted(evidence.HOST_ONLY_METHODS))
            executed = "".join(f'<testcase name="{name}"/>' for name in sorted(evidence.REQUIRED_CONNECTED_METHODS))
            total = len(evidence.REQUIRED_CONNECTED_METHODS) + len(evidence.HOST_ONLY_METHODS) + 1
            xml.write_text(f'<testsuite tests="{total}" failures="0" errors="0" skipped="{len(evidence.HOST_ONLY_METHODS) + 1}">{executed}<testcase name="extraSkip"><skipped/></testcase>{skipped}</testsuite>', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "skip set differs"):
                evidence.summarize_xml([xml])

    def test_connected_xml_rejects_missing_required_test(self):
        with tempfile.TemporaryDirectory() as directory:
            xml = Path(directory) / "tests.xml"
            skipped = "".join(f'<testcase name="{name}"><skipped/></testcase>' for name in sorted(evidence.HOST_ONLY_METHODS))
            required = sorted(evidence.REQUIRED_CONNECTED_METHODS)
            executed = "".join(f'<testcase name="{name}"/>' for name in required[:-1])
            total = len(required) - 1 + len(evidence.HOST_ONLY_METHODS)
            xml.write_text(
                f'<testsuite tests="{total}" failures="0" errors="0" skipped="{len(evidence.HOST_ONLY_METHODS)}">{executed}{skipped}</testsuite>',
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "method set mismatch"):
                evidence.summarize_xml([xml])

    def test_connected_xml_rejects_duplicate_required_test(self):
        with tempfile.TemporaryDirectory() as directory:
            xml = Path(directory) / "tests.xml"
            skipped = "".join(f'<testcase name="{name}"><skipped/></testcase>' for name in sorted(evidence.HOST_ONLY_METHODS))
            required = sorted(evidence.REQUIRED_CONNECTED_METHODS)
            executed = "".join(f'<testcase name="{name}"/>' for name in required)
            duplicate = f'<testcase name="{required[0]}"/>'
            total = len(required) + len(evidence.HOST_ONLY_METHODS) + 1
            xml.write_text(
                f'<testsuite tests="{total}" failures="0" errors="0" skipped="{len(evidence.HOST_ONLY_METHODS)}">{executed}{duplicate}{skipped}</testsuite>',
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "method set mismatch"):
                evidence.summarize_xml([xml])


if __name__ == "__main__":
    unittest.main()
