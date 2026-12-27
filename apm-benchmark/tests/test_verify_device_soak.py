"""Deterministic tests for the physical-device soak budget gate."""

from __future__ import annotations

import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).resolve().parents[1] / "verify_device_soak.py"
SPEC = importlib.util.spec_from_file_location("verify_device_soak", MODULE_PATH)
assert SPEC is not None and SPEC.loader is not None
VERIFIER = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = VERIFIER
SPEC.loader.exec_module(VERIFIER)


class DeviceSoakVerifierTest(unittest.TestCase):
    """Covers evidence integrity, resource ceilings, and power requirements."""

    def setUp(self) -> None:
        """Create isolated checked-in-style budgets and one passing result."""
        self.temp_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temp_directory.name)
        self.budget_path = self.root / "budgets.json"
        self.result_path = self.root / "result.json"
        profile = {
            "minObservedDurationSeconds": 20,
            "minProcessStarts": 2,
            "requirePhysicalDevice": True,
            "requireOfflineCollector": True,
            "requirePowerEvidence": False,
            "maxStartupDeltaMs": 250,
            "maxSdkInitMs": 200,
            "maxMainThreadOperationP95Us": 2000,
            "maxCpuAveragePercent": 20,
            "maxPssGrowthKb": 65536,
            "maxDiskGrowthBytes": 73400320,
            "maxChargeConsumptionMahPerHour": 300,
            "maxThermalStatus": 4,
        }
        self.budget_path.write_text(
            json.dumps({"schemaVersion": 1, "profiles": {"smoke": profile, "24h": profile}}),
            encoding="utf-8",
        )
        self.result = {
            "schemaVersion": 2,
            "profile": "smoke",
            "device": {"isEmulator": False},
            "config": {
                "offlineCollector": True,
                "clockTicksPerSecond": 100,
                "appDataResetStrategy": "pm-clear",
                "transientAdbRetryCount": 0,
                "adbReconnectTimeoutSeconds": 30,
            },
            "control": {
                "probe": {"sdkEnabled": False},
                "samples": [
                    {"elapsed_seconds": 0, "cpu_jiffies": 100},
                    {"elapsed_seconds": 10, "cpu_jiffies": 110},
                ],
            },
            "segments": [
                {
                    "runId": "segment-1",
                    "probe": {
                        "runId": "segment-1",
                        "sdkEnabled": True,
                        "offlineCollector": True,
                        "observedDurationMs": 15_000,
                    },
                    "samples": [
                        {"elapsed_seconds": 0, "cpu_jiffies": 100},
                        {"elapsed_seconds": 15, "cpu_jiffies": 175},
                    ],
                },
                {
                    "runId": "segment-2",
                    "probe": {
                        "runId": "segment-2",
                        "sdkEnabled": True,
                        "offlineCollector": True,
                        "observedDurationMs": 15_000,
                    },
                    "samples": [
                        {"elapsed_seconds": 0, "cpu_jiffies": 200},
                        {"elapsed_seconds": 15, "cpu_jiffies": 275},
                    ],
                },
            ],
            "summary": {
                "observedDurationSeconds": 30,
                "processStarts": 2,
                "startupDeltaMs": 10,
                "sdkInitMaxMs": 50,
                "mainThreadOperationP95Us": 500,
                "cpuAveragePercent": 5,
                "cpuControlPercent": 1,
                "cpuEnabledAveragePercent": 5,
                "cpuDeltaPercent": 4,
                "pssGrowthKb": 1024,
                "diskGrowthBytes": 4096,
                "chargeConsumptionMahPerHour": None,
                "powerSource": None,
                "thermalMaxStatus": 1,
            },
        }
        self._write_result()

    def tearDown(self) -> None:
        """Remove temporary files created by the test."""
        self.temp_directory.cleanup()

    def _write_result(self) -> None:
        """Persist the current mutable result fixture."""
        self.result_path.write_text(json.dumps(self.result), encoding="utf-8")

    def _verify_smoke(self) -> list[str]:
        """Load and verify the smoke fixture through the public helpers."""
        profile = VERIFIER.load_profile(self.budget_path, "smoke")
        result = VERIFIER.load_result(self.result_path, "smoke")
        return VERIFIER.verify_result(profile, result)

    def _promote_to_schema_three(self) -> None:
        """Add the reproducibility provenance required by current artifacts."""
        self.result["schemaVersion"] = 3
        self.result["generatedAtUtc"] = "2026-07-31T00:00:00+00:00"
        self.result["apkSha256"] = "a" * 64
        self.result["device"].update(
            {
                "serial": "physical-1",
                "manufacturer": "Example",
                "model": "Phone",
                "device": "device-code",
                "fingerprint": "example/device/release",
                "primaryAbi": "arm64-v8a",
                "apiLevel": 34,
            }
        )
        self.result["provenance"] = {
            "matrixSchemaVersion": 1,
            "matrixSha256": "b" * 64,
            "budgetsSha256": "c" * 64,
            "runnerSha256": "d" * 64,
            "laneId": "modern-api34-36",
            "sourceRevision": "e" * 40,
            "sourceDirty": False,
        }

    def test_complete_physical_smoke_result_passes(self) -> None:
        """A complete physical A/B result below every ceiling passes."""
        self.assertGreater(len(self._verify_smoke()), 1)

    def test_emulator_or_online_collector_evidence_fails(self) -> None:
        """Neither emulator data nor a successful collector path can satisfy the gate."""
        self.result["device"]["isEmulator"] = True
        self.result["config"]["offlineCollector"] = False
        self._write_result()

        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "emulator"):
            self._verify_smoke()

    def test_short_duration_or_too_few_restarts_fails(self) -> None:
        """A parser-valid but incomplete campaign cannot pass."""
        self.result["summary"]["observedDurationSeconds"] = 19
        self.result["summary"]["processStarts"] = 1
        self._write_result()

        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "duration"):
            self._verify_smoke()

    def test_any_resource_overage_fails(self) -> None:
        """One exceeded CPU ceiling fails the complete resource gate."""
        self.result["summary"]["cpuAveragePercent"] = 20.1
        self._write_result()

        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "cpuAveragePercent"):
            self._verify_smoke()

    def test_schema_two_requires_consistent_cpu_attribution(self) -> None:
        """New artifacts fail closed when A/B CPU fields are missing or inconsistent."""
        del self.result["summary"]["cpuControlPercent"]
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "cpuControlPercent",
        ):
            self._verify_smoke()

        self.result["summary"]["cpuControlPercent"] = 1
        self.result["summary"]["cpuDeltaPercent"] = 3
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "enabled minus control",
        ):
            self._verify_smoke()

    def test_schema_three_requires_complete_clean_provenance(self) -> None:
        """Current artifacts require device, source, input, and runner identity."""
        self._promote_to_schema_three()
        self._add_consistent_raw_evidence()
        self._write_result()

        self.assertTrue(any("duration=" in message for message in self._verify_smoke()))

        self.result["provenance"]["sourceDirty"] = True
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "sourceDirty",
        ):
            self._verify_smoke()

        self.result["provenance"]["sourceDirty"] = False
        self.result["provenance"]["runnerSha256"] = "not-a-hash"
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "runnerSha256",
        ):
            self._verify_smoke()

    def test_schema_one_result_remains_compatible(self) -> None:
        """Historical artifacts retain the original absolute CPU gate semantics."""
        self.result["schemaVersion"] = 1
        del self.result["summary"]["cpuControlPercent"]
        del self.result["summary"]["cpuEnabledAveragePercent"]
        del self.result["summary"]["cpuDeltaPercent"]
        self._write_result()

        messages = self._verify_smoke()

        self.assertTrue(any("cpuAveragePercent" in message for message in messages))

    def test_schema_two_cpu_summary_must_match_raw_samples(self) -> None:
        """Attribution fields cannot disagree with retained raw process evidence."""
        self.result["control"]["samples"][-1]["cpu_jiffies"] = 120
        self._write_result()

        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "raw control samples",
        ):
            self._verify_smoke()

    def test_long_profile_requires_power_evidence(self) -> None:
        """Long campaigns fail closed when charge or external-meter evidence is absent."""
        budgets = json.loads(self.budget_path.read_text(encoding="utf-8"))
        budgets["profiles"]["24h"]["requirePowerEvidence"] = True
        self.budget_path.write_text(json.dumps(budgets), encoding="utf-8")
        self.result["profile"] = "24h"
        self._write_result()
        profile = VERIFIER.load_profile(self.budget_path, "24h")
        result = VERIFIER.load_result(self.result_path, "24h")

        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "power evidence"):
            VERIFIER.verify_result(profile, result)

    def test_power_evidence_requires_a_source(self) -> None:
        """A bare numeric power value is rejected without acquisition provenance."""
        self.result["summary"]["chargeConsumptionMahPerHour"] = 12.5
        self._write_result()

        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "powerSource"):
            self._verify_smoke()

    def test_adb_retry_provenance_must_be_well_formed(self) -> None:
        """New transport/reset evidence rejects invalid strategy and retry values."""
        self.result["config"]["appDataResetStrategy"] = "clear-everything"
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "appDataResetStrategy",
        ):
            self._verify_smoke()

        self.result["config"]["appDataResetStrategy"] = "uninstall-reinstall"
        self.result["config"]["transientAdbRetryCount"] = -1
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "transientAdbRetryCount",
        ):
            self._verify_smoke()

        self.result["config"]["transientAdbRetryCount"] = 0
        self.result["config"]["adbReconnectTimeoutSeconds"] = 601
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "adbReconnectTimeoutSeconds",
        ):
            self._verify_smoke()


    def _add_consistent_raw_evidence(self) -> None:
        """Attach raw startup/probe/resource inputs that reproduce the fixture summary."""
        self.result["control"]["startupMs"] = 100
        for segment in self.result["segments"]:
            segment["startupMs"] = 110
            segment["probe"]["initDurationNs"] = 50_000_000
            segment["probe"]["operationP95Ns"] = 500_000
        self.result["segments"][0]["samples"][0].update(
            {"pss_kb": 10000, "disk_bytes": 1000, "thermal_status": 0}
        )
        self.result["segments"][0]["samples"][1].update(
            {"pss_kb": 10500, "disk_bytes": 3000, "thermal_status": 1}
        )
        self.result["segments"][1]["samples"][0].update(
            {"pss_kb": 10800, "disk_bytes": 4000, "thermal_status": 1}
        )
        self.result["segments"][1]["samples"][1].update(
            {"pss_kb": 11024, "disk_bytes": 5096, "thermal_status": 1}
        )

    def test_summary_startup_init_p95_must_match_raw_evidence(self) -> None:
        """Startup/init/P95 summaries reconcile against retained raw evidence."""
        self._add_consistent_raw_evidence()
        self._write_result()
        self.assertGreater(len(self._verify_smoke()), 1)

        self.result["summary"]["startupDeltaMs"] = 11
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "raw startup times",
        ):
            self._verify_smoke()

        self.result["summary"]["startupDeltaMs"] = 10
        self.result["summary"]["sdkInitMaxMs"] = 51
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "raw probe init durations",
        ):
            self._verify_smoke()

        self.result["summary"]["sdkInitMaxMs"] = 50
        self.result["summary"]["mainThreadOperationP95Us"] = 501
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "raw probe P95 values",
        ):
            self._verify_smoke()

    def test_schema_three_requires_raw_startup_and_probe_evidence(self) -> None:
        """Current artifacts cannot omit the raw inputs behind their summary."""
        self._promote_to_schema_three()
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "required by result schema 3",
        ):
            self._verify_smoke()

        self._add_consistent_raw_evidence()
        self._write_result()
        self.assertGreater(len(self._verify_smoke()), 1)

    def test_uid_power_summary_must_match_raw_samples(self) -> None:
        """Batterystats power rates recompute from the first/last raw UID values."""
        self.result["segments"][0]["samples"][0]["uid_power_mah"] = 1.0
        self.result["segments"][1]["samples"][-1]["uid_power_mah"] = 2.0
        # 1 mAh over 30 observed seconds = 120 mAh/hour.
        self.result["summary"]["chargeConsumptionMahPerHour"] = 120.0
        self.result["summary"]["powerSource"] = "android-batterystats-uid"
        self._write_result()
        self.assertGreater(len(self._verify_smoke()), 1)

        self.result["summary"]["chargeConsumptionMahPerHour"] = 119.0
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "raw UID power samples",
        ):
            self._verify_smoke()

        self.result["summary"]["chargeConsumptionMahPerHour"] = 120.0
        self.result["segments"][1]["samples"][-1]["uid_power_mah"] = 1.0
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "increasing raw UID evidence",
        ):
            self._verify_smoke()

    def test_power_source_must_be_a_known_acquisition(self) -> None:
        """An unrecognized power source cannot bypass raw-evidence reconciliation."""
        self.result["summary"]["chargeConsumptionMahPerHour"] = 12.5
        self.result["summary"]["powerSource"] = "magic-meter"
        self._write_result()
        with self.assertRaisesRegex(
            VERIFIER.DeviceSoakVerificationError,
            "powerSource must be",
        ):
            self._verify_smoke()

    def test_pss_disk_thermal_summaries_must_match_raw_samples(self) -> None:
        """PSS growth, disk growth, and thermal max reconcile against raw enabled samples."""
        self.result["segments"][0]["samples"][0].update(
            {"pss_kb": 10000, "disk_bytes": 1000, "thermal_status": 0}
        )
        self.result["segments"][0]["samples"][1].update(
            {"pss_kb": 10500, "disk_bytes": 3000, "thermal_status": 1}
        )
        self.result["segments"][1]["samples"][0].update(
            {"pss_kb": 10800, "disk_bytes": 4000, "thermal_status": 1}
        )
        self.result["segments"][1]["samples"][1].update(
            {"pss_kb": 11024, "disk_bytes": 5096, "thermal_status": 1}
        )
        self._write_result()
        self.assertGreater(len(self._verify_smoke()), 1)

        self.result["summary"]["pssGrowthKb"] = 500
        self._write_result()
        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "pss_kb"):
            self._verify_smoke()

        self.result["summary"]["pssGrowthKb"] = 1024
        self.result["summary"]["diskGrowthBytes"] = 2000
        self._write_result()
        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "disk_bytes"):
            self._verify_smoke()

        self.result["summary"]["diskGrowthBytes"] = 4096
        self.result["summary"]["thermalMaxStatus"] = 0
        self._write_result()
        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "thermal_status"):
            self._verify_smoke()

    def test_schema_three_requires_raw_pss_disk_thermal_samples(self) -> None:
        """Schema 3 artifacts fail closed when raw pss_kb, disk_bytes, or thermal_status are omitted."""
        self._promote_to_schema_three()
        self._add_consistent_raw_evidence()
        del self.result["segments"][0]["samples"][0]["pss_kb"]
        self._write_result()
        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "pss_kb.*schema 3"):
            self._verify_smoke()

        self._add_consistent_raw_evidence()
        del self.result["segments"][0]["samples"][0]["disk_bytes"]
        self._write_result()
        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "disk_bytes.*schema 3"):
            self._verify_smoke()

        self._add_consistent_raw_evidence()
        del self.result["segments"][0]["samples"][0]["thermal_status"]
        self._write_result()
        with self.assertRaisesRegex(VERIFIER.DeviceSoakVerificationError, "thermal_status.*schema 3"):
            self._verify_smoke()


if __name__ == "__main__":
    unittest.main()
