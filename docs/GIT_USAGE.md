# Git usage for VoiceCamera (local backup & restore)

Git is installed on this machine. The project repo lives at `/home/ai/VoiceCamera`.
History is stored in the hidden `.git/` folder — no GitHub account required.

## Concepts (30 seconds)

| Term | Meaning |
|------|---------|
| **Commit** | A saved snapshot / restore point |
| **Tag** | A name on a commit (e.g. `v5.0.0`) |
| **Branch** | A line of commits (default: `master`) |
| **Staging** | `git add` — pick files for the next commit |

Folder backups under `VoiceCamera-backups/` (APK + full source copy) complement Git.
Use **Git** for frequent restore points; use **folder backups** for major releases.

## One-time: your identity on commits

Run once (labels commits only; nothing is emailed):

```bash
git config --global user.name "Your Name"
git config --global user.email "you@example.com"
```

## Daily workflow

```bash
cd /home/ai/VoiceCamera

git status              # what changed
git diff                # line-by-line (optional)

git add -A              # stage all tracked changes (.gitignore excludes secrets/build)
git commit -m "Short description of why"

git log --oneline --graph --decorate -20
git tag -l              # list release tags
```

## Restore / undo

| Goal | Command |
|------|---------|
| Discard edits to one file | `git restore path/to/file.kt` |
| Discard all uncommitted edits | `git restore .` (destructive) |
| Look at old release (read-only) | `git checkout v5.0.0` |
| Return to latest | `git checkout master` |
| Reset entire project to a tag | `git reset --hard v5.0.0` |

**Warning:** `git reset --hard` deletes commits and uncommitted work after that point on the current branch.

Safer before risky experiments:

```bash
git branch my-experiment    # bookmark current state
# ... edit ...
git checkout master         # back to main line
```

## Release tags

After a release bump in `app/build.gradle.kts`:

```bash
git add -A
git commit -m "VoiceCamera v5.1.0 — describe changes"
git tag -a v5.1.0 -m "Release 5.1.0"
```

## Local bare backup mirror

A copy of the Git database (no working files) at:

`/home/ai/VoiceCamera-backups/VoiceCamera.git`

Refresh after commits:

```bash
cd /home/ai/VoiceCamera
git push /home/ai/VoiceCamera-backups/VoiceCamera.git master
git push /home/ai/VoiceCamera-backups/VoiceCamera.git --tags
```

Copy `VoiceCamera.git` to a USB drive for off-machine backup.

## What Git ignores (see `.gitignore`)

- `keystore/`, `keystore.properties` (signing secrets)
- `**/build/`, `*.apk`, `*.aab`
- `app/src/main/assets/vosk-model-small-cn-0.22/` (downloaded at build time)
- `local.properties`

Never force-add secrets with `git add -f` on those paths.
