# ACP probes

Wire-shape probes against the bundled OpenCode 2.3.2 ACP agent,
following the pattern of the question-tool probe (#47, in the
`dunecache/samura` repo). Each `probe_*.py` spawns
`$BIN acp` with the bionic env under a scratch `HOME_DIR` and
writes a secret-scrubbed fixture; each `FINDINGS-*.md` records the
settled wire semantics and the recommendation for the follow-up
ticket.

| Issue | Probe | Findings | Follow-up |
|---|---|---|---|
| #53 remote MCP from config | `probe_mcp_config.py` + `mcp_test_server.py` | `FINDINGS-mcp-config.md` | #64, #65 |
| #54 prompt steering | `probe_steering.py` | `FINDINGS-steering.md` | #67 |
| #55 fork/resume/close | `probe_fork_resume_close.py` | `FINDINGS-fork-resume-close.md` | #62 |
| #68 OAuth sign-in paths | `probe_oauth_paths.py` | `FINDINGS-oauth.md` | #69, #65 |

Run on device (Android, Termux shell) with the provisioned bionic
binary, e.g.:

```
BIN=$HOME/opencode-minimal/bin/opencode HOME_DIR=~/scratch \
SPIKE_PREFIX=$HOME/opencode-minimal \
python3 spike/probe_steering.py
```

Evidence status lives in each FINDINGS file: source-verified
against the pinned `v2.3.2` tag vs captured on device. Fixtures
appear here only once a device run produced them.
