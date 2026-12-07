# Hardware run — YYYY-MM-DD

<!--
Copy to docs/test-results/<YYYY-MM-DD>-hardware.md (09-testing/device-matrix.md "Recording results").
Record the numbers, not pass/fail. A failure with its cause is worth more than a green tick.
Never record a result for a device you did not run on, and a Pixel result does not cover the Redmi or Narzo.
-->

build: <git sha>
PC: <model, Windows build, Wi-Fi adapter>
Network: <router, band 2.4/5 GHz, RSSI dBm, other traffic>

## PC ↔ Pixel 6a

| Check | Result | Numbers / notes |
|---|---|---|
| Pairs; SAS matched | | |
| 1 GB transfer, hash verified | | MB/s; iperf3 baseline MB/s |
| Resume after Wi-Fi drop | | outage length; bytes re-sent |
| Realtime p99 idle (NFR-1, ≤ 25 ms) | | `connect latency --peer …` |
| Realtime p99 under bulk (NFR-2, ≤ 40 ms, ≤ 1.6× idle) | | |
| Connected after 30 min screen off | | |

## PC ↔ Redmi Pad

| Check | Result | Numbers / notes |
|---|---|---|
| OEM onboarding completed | | which settings |
| Connected after 2 h screen off | | |
| Transfer completes with screen off | | |
| Battery over 2 h idle (NFR-8) | | % |

## PC ↔ Realme Narzo

| Check | Result | Numbers / notes |
|---|---|---|
| OEM onboarding completed | | |
| Connected after 2 h screen off | | |

## Notes

<!-- Anything surprising, with the reason it happened. -->
