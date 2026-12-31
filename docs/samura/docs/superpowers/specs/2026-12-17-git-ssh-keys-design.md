# Git over SSH in Samura

**Date:** 2026-12-17
**Status:** proposed

## Intent

Let git commands run inside Samura (by OpenCode's shell tool) authenticate
to private repositories over SSH. The user can either generate a new key
on the device or paste an existing private key, then copy the public key
into GitHub/GitLab.

## Why now

The bootstrap already ships `git`, but not an SSH client. `git` only
recommends `openssh`, so `git clone git@...` and `git push` fail today.
There is no key-management surface, and `HOME` is app-private, so a key
at `~/.ssh` is the right place but currently has no way in.

## Goals

- Generate an ed25519 key in `$HOME/.ssh` and show/copy its public key.
- Import an existing unencrypted private key by pasting it.
- Make `git` over SSH work from OpenCode's shell without a terminal or
  a host-key prompt.
- Keep the private key in app-private storage; never log or export it.
- Work offline after installation (no runtime package install).

## Non-goals

- Running an SSH server or exposing the device to remote shells.
- `ssh-agent`, passphrase-protected keys, or per-key passphrases.
- Multiple keys/accounts, custom host aliases, or host-key management UI.
- HTTPS credential helpers or token storage.
- An in-app terminal.

## Approaches considered

1. **Bundle `openssh` in the bootstrap seed (chosen).** One bootstrap
   rebuild, then SSH works offline forever. Adds a few MB and one more
   audited seed package.
2. **Install `openssh` on first use via apt.** Smaller seed, but the
   first git-over-SSH needs network, apt state, and a new provisioning
   failure path. Rejected: git must work without a network round-trip
   just to set up credentials.
3. **Use HTTPS + a personal access token instead.** Less work, but it is
   not SSH and the user asked for SSH remotes. Rejected.

## Design

### Bootstrap

Add `openssh` to the seed list in `packages/scripts/build-bootstraps.sh`
(21 seeds). The bootstrap audit requires `bin/ssh` and `bin/ssh-keygen`
and keeps the existing no-`termux-tools`/no-`apt`/no-`python3` checks.
Publish a new bootstrap release and bump the app's URL + SHA-256 pin.

### Key layout

All state lives under `$HOME/.ssh`:

- `id_samura` — private key, mode 600.
- `id_samura.pub` — public key, mode 644.
- `config` — mode 600, with a marked block:

```
# samura-git-ssh begin
Host github.com gitlab.com
  IdentityFile ~/.ssh/id_samura
  IdentitiesOnly yes
  StrictHostKeyChecking accept-new
# samura-git-ssh end
```

The block is added/appended without disturbing existing config lines and
removed on delete. `accept-new` is a first-use trust decision: there is no
TTY for a host-key prompt, so a strict prompt would hang. This is a v1
tradeoff; host-key verification UI is a later concern.

### Key operations

`SshKeys` owns file layout and policy; `SshKeygenProcess` runs the bundled
`ssh-keygen` with the app's prefix environment.

- **Status:** present when `id_samura` exists; public key read from
  `id_samura.pub`.
- **Generate:** `ssh-keygen -q -t ed25519 -N "" -C samura -f id_samura`.
  Refuses to overwrite an existing key.
- **Import:** writes the pasted key to a temp file, validates it with
  `ssh-keygen -y -f <temp>` (which also derives the public key), then
  atomically moves it into place. Invalid input leaves any existing key
  untouched and removes the temp file.
- **Delete:** removes the private key, public key, and the marked config
  block; preserves unrelated config lines.

### Service surface

`TermuxService` exposes local-binder methods so the home activity never
touches files directly:

- `SshKeys.Status getSamuraSshKeyStatus()`
- `SshKeys.Status samuraGenerateSshKey()`
- `SshKeys.Status samuraImportSshKey(String privateKeyText)`
- `boolean samuraDeleteSshKey()`

### UI

The sessions sheet gets a quiet `SSH keys` row below `New session`, with a
subline showing `Key ready` or `Not set up`. Tapping it opens an
`SSH keys` sheet.

No key:

```
SSH keys
Use a key for private git clones and pushes over SSH.
No key yet
[Generate key]  [Import key]
```

Key present:

```
SSH keys
Use a key for private git clones and pushes over SSH.
Key ready
Public key
ssh-ed25519 AAAA... samura
[Copy public key]
[Remove key]
```

Import opens a second sheet with a multiline paste field and an `Import`
button. Every action reports success/failure via the existing toast and
refreshes the sheet. Controls are >=44dp and use the Quiet Terminal
tokens; no new dependencies or Compose.

## Security notes

- The private key lives in app-private storage and is never displayed
  after import.
- The public key is selectable and copyable.
- `ssh-keygen` validates imported keys; malformed or encrypted keys are
  rejected readably.
- `IdentitiesOnly yes` keeps the app from offering unrelated agent keys.
- v1 does not support passphrases because there is no agent or prompt
  path for non-interactive git.

## What is left to the builder

- Exact error copy and sheet spacing.
- Whether the public key is shown in a selectable box, a copy button, or
  both (the plan specifies both).
- Fingerprint display (not required for v1).
- Manual device verification steps.
