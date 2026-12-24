#!/usr/bin/env python3
"""
android-github-updater-kit / setup_updater.py

Drop-in GitHub Auto-Updater & Signing kit for ANY Android Gradle (Kotlin DSL) repo.

Zero pip dependencies (Python stdlib only). Optional tkinter GUI with clean CLI
fallback (`--cli`). Run `--dry-run` to preview detection without touching files.

What it does:
  1. Auto-detects repo root, GitHub owner/repo, default branch, applicationId,
     namespace, buildConfig state, and derives the rolling APK asset name.
  2. Idempotently patches .gitignore (signing/secret artifacts).
  3. Renders templates/build-head.yml  -> .github/workflows/build-head.yml
     Renders templates/file_paths.xml  -> app/src/main/res/xml/file_paths.xml (if missing)
     Renders templates/GitHubUpdater.kt-> app/src/main/java/<ns_path>/updater/GitHubUpdater.kt
  4. Read-only checks on AndroidManifest.xml and app/build.gradle.kts, printing
     the exact snippets to add when wiring is missing.
  5. Interactive signing setup: generates a keystore OUTSIDE the repo with keytool,
     Base64-encodes it in memory, and pushes the 5 GitHub Actions secrets via `gh`
     (piped through stdin, never via shell history or files). Raw secrets are never
     written to disk inside the repo.
"""

from __future__ import annotations

import argparse
import base64
import getpass
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

GITIGNORE_ENTRIES = [
    "*.jks",
    "*.keystore",
    "*.p12",
    "*base64*.txt",
    ".env",
    "local.properties",
    "tools/*.exe",
    "android-github-updater-kit.zip",
]

SECRET_NAMES = [
    "KEYSTORE_BASE64",
    "KEYSTORE_PASSWORD",
    "KEY_ALIAS",
    "KEY_PASSWORD",
    "UPDATER_GITHUB_PAT",
]

GRADLE_SNIPPET = '''\
// --- app/build.gradle.kts wiring (top-level, before `android { }`) ---
import java.io.File

val gitSha = System.getenv("GIT_SHA")?.trim()?.take(7)?.ifEmpty { null } ?: "local"
val ciVersionCode = System.getenv("CI_VERSION_CODE")?.trim()?.toIntOrNull() ?: 1
val githubOwner = System.getenv("GITHUB_OWNER")?.trim().orEmpty()
val githubRepo = System.getenv("GITHUB_REPO")?.trim()?.ifEmpty { null } ?: "REPO_NAME"
val githubPat = System.getenv("UPDATER_GITHUB_PAT")?.trim().orEmpty()

val keystorePath = System.getenv("KEYSTORE_PATH")?.trim().orEmpty()
val keystorePassword = System.getenv("KEYSTORE_PASSWORD").orEmpty()
val keyAliasValue = System.getenv("KEY_ALIAS").orEmpty()
val keyPasswordValue = System.getenv("KEY_PASSWORD").orEmpty()
val hasReleaseKeystore = keystorePath.isNotEmpty() && File(keystorePath).isFile

// --- inside defaultConfig { } ---
versionCode = ciVersionCode
versionName = "1.0-$gitSha"
buildConfigField("String", "GIT_SHA", "\\"$gitSha\\"")
buildConfigField("String", "GITHUB_OWNER", "\\"$githubOwner\\"")
buildConfigField("String", "GITHUB_REPO", "\\"$githubRepo\\"")
buildConfigField("String", "GITHUB_PAT", "\\"$githubPat\\"")

// --- inside android { } ---
signingConfigs {
    if (hasReleaseKeystore) {
        create("release") {
            storeFile = File(keystorePath)
            storePassword = keystorePassword
            keyAlias = keyAliasValue
            keyPassword = keyPasswordValue
        }
    }
}
buildFeatures { buildConfig = true }

// --- inside buildTypes.release { } ---
signingConfig = if (hasReleaseKeystore) signingConfigs.getByName("release")
                else signingConfigs.getByName("debug")
'''

MANIFEST_SNIPPET = '''\
<!-- --- app/src/main/AndroidManifest.xml (root level) --- -->
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />

<!-- --- inside <application> ... </application> --- -->
<provider
    android:name="androidx.core.content.FileProvider"
    android:authorities="${applicationId}.fileprovider"
    android:exported="false"
    android:grantUriPermissions="true">
    <meta-data
        android:name="android.support.FILE_PROVIDER_PATHS"
        android:resource="@xml/file_paths" />
</provider>
'''


# ---------------------------------------------------------------------------
# Small helpers
# ---------------------------------------------------------------------------

def run(cmd: list[str], cwd: Path | None = None) -> str:
    try:
        out = subprocess.run(
            cmd, cwd=str(cwd) if cwd else None,
            capture_output=True, text=True, timeout=30,
        )
        return out.stdout.strip() if out.returncode == 0 else ""
    except (OSError, subprocess.SubprocessError):
        return ""


def run_ok(cmd: list[str], cwd: Path | None = None) -> bool:
    try:
        return subprocess.run(
            cmd, cwd=str(cwd) if cwd else None,
            capture_output=True, timeout=30,
        ).returncode == 0
    except (OSError, subprocess.SubprocessError):
        return False


def info(msg: str) -> None:
    print(f"  [i] {msg}")


def ok(msg: str) -> None:
    print(f"  [+] {msg}")


def warn(msg: str) -> None:
    print(f"  [!] {msg}")


def err(msg: str) -> None:
    print(f"  [x] {msg}", file=sys.stderr)


# ---------------------------------------------------------------------------
# Detection
# ---------------------------------------------------------------------------

class Project:
    def __init__(self) -> None:
        self.root: Path = Path(".")
        self.owner: str = ""
        self.repo: str = ""
        self.branch: str = "main"
        self.application_id: str = ""
        self.namespace: str = ""
        self.build_config_enabled: bool = False
        self.gradle_file: Path | None = None
        self.apk_name: str = ""
        self.app_name: str = ""

    @property
    def keystore_basename(self) -> str:
        return f"{self.repo.lower()}.jks"

    def summary(self) -> str:
        return "\n".join([
            f"  Repo root     : {self.root}",
            f"  GitHub        : {self.owner}/{self.repo}",
            f"  Default branch: {self.branch}",
            f"  applicationId : {self.application_id or '(not detected)'}",
            f"  namespace     : {self.namespace or '(not detected)'}",
            f"  buildConfig   : {'enabled' if self.build_config_enabled else 'MISSING'}",
            f"  APK asset name: {self.apk_name}",
        ])


def find_repo_root(start: Path) -> Path | None:
    cur = start.resolve()
    for candidate in [cur, *cur.parents]:
        # .git is a directory in normal clones and a FILE in git worktrees —
        # exists() covers both.
        if (candidate / ".git").exists():
            return candidate
    return None


def parse_remote_url(url: str) -> tuple[str, str] | None:
    url = url.strip().rstrip("/")
    if not url:
        return None
    # Supported formats:
    #   https://github.com/owner/repo(.git)
    #   https://user(:token)?@github.com/owner/repo(.git)   (token stripped)
    #   git@github.com:owner/repo(.git)
    #   ssh://git@github.com(:port)/owner/repo(.git)
    url = re.sub(r"\.git/?$", "", url)
    m = re.search(r"(?:^|[:/])([^/:]+)/([^/]+?)/?$", url)
    if m and m.group(1) and m.group(2):
        return m.group(1), m.group(2)
    return None


def detect_branch(root: Path) -> str:
    """Detached-HEAD / worktree-safe default-branch detection."""
    branch = run(["git", "symbolic-ref", "--short", "HEAD"], cwd=root)
    if branch:
        return branch
    # Detached HEAD (common in worktrees): fall back to origin/HEAD
    origin_head = run(["git", "symbolic-ref", "--short", "refs/remotes/origin/HEAD"], cwd=root)
    if origin_head:
        # e.g. "origin/main" -> "main"
        return origin_head.split("/", 1)[1] if origin_head.startswith("origin/") else origin_head
    for name in ("main", "master"):
        if run_ok(["git", "rev-parse", "--verify", f"refs/heads/{name}"], cwd=root) or \
           run_ok(["git", "rev-parse", "--verify", f"refs/remotes/origin/{name}"], cwd=root):
            return name
    warn("Could not detect default branch — assuming 'main'.")
    return "main"


def detect_project(target: Path | None) -> Project | None:
    script_dir = Path(__file__).resolve().parent
    root = None
    if target:
        root = find_repo_root(target) or (target.resolve() if target.exists() else None)
    if root is None:
        root = find_repo_root(script_dir)
    if root is None:
        root = find_repo_root(Path.cwd())
    if root is None:
        err("Could not locate a Git repository root. Pass --path <repo>.")
        return None

    p = Project()
    p.root = root

    remote = run(["git", "remote", "get-url", "origin"], cwd=root)
    parsed = parse_remote_url(remote)
    if parsed:
        p.owner, p.repo = parsed
    else:
        p.repo = root.name
        warn("Could not parse `git remote get-url origin`; using folder name "
             f"'{p.repo}' as repo. Set owner via editing this run's output if needed.")

    p.branch = detect_branch(root)

    for name in ("build.gradle.kts", "build.gradle"):
        gradle = root / "app" / name
        if gradle.is_file():
            p.gradle_file = gradle
            break

    if p.gradle_file:
        text = p.gradle_file.read_text(encoding="utf-8", errors="replace")
        # Kotlin DSL: applicationId = "com.x" | Groovy DSL: applicationId 'com.x' / "com.x"
        m = re.search(r'applicationId\s*(?:=\s*)?["\']([^"\']+)["\']', text)
        if m:
            p.application_id = m.group(1)
        m = re.search(r'namespace\s*(?:=\s*)?["\']([^"\']+)["\']', text)
        if m:
            p.namespace = m.group(1)
        p.build_config_enabled = bool(
            re.search(r"buildConfig\s*(?:=\s*)?true", text)
            or re.search(r"buildConfigField", text)
        )
        if not p.namespace:
            p.namespace = p.application_id
    else:
        warn("No app/build.gradle(.kts) found — is this an Android Gradle project?")

    p.app_name = p.repo
    p.apk_name = f"{p.repo}-latest.apk"
    return p


def render_placeholders(p: Project) -> dict[str, str]:
    return {
        "BRANCH": p.branch,
        "APP_NAME": p.app_name,
        "PACKAGE_NAME": p.namespace or "com.example.app",
        "APK_NAME": p.apk_name,
        "KEYSTORE_BASENAME": p.keystore_basename,
    }


def render(template_text: str, values: dict[str, str]) -> str:
    out = template_text
    for key, val in values.items():
        out = out.replace("{{" + key + "}}", val)
    return out


def assert_fully_rendered(text: str, dest: Path, root: Path) -> bool:
    """Fail loudly if any {{PLACEHOLDER}} token survived rendering."""
    leftover = sorted(set(re.findall(r"\{\{[A-Za-z_]+\}\}", text)))
    if leftover:
        try:
            shown = str(dest.relative_to(root))
        except ValueError:
            shown = str(dest)
        err(f"Unreplaced placeholders in {shown}: {', '.join(leftover)}")
        return False
    return True


def write_text_safely(dest: Path, content: str, root: Path, dry: bool, force: bool) -> bool:
    """Write dest; never silently clobber a customized file. Backs up on --force."""
    if dest.is_file():
        current = dest.read_text(encoding="utf-8", errors="replace")
        if current == content:
            ok(f"{dest.relative_to(root)} already up to date.")
            return True
        if not force:
            warn(f"{dest.relative_to(root)} exists and differs from the rendered template. "
                 "Skipped to protect customizations. Re-run with --force to overwrite "
                 "(a .bak copy is kept).")
            return False
        if not dry:
            backup = dest.with_suffix(dest.suffix + ".bak")
            backup.write_text(current, encoding="utf-8", newline="\n")
            info(f"Backed up existing file to {backup.relative_to(root)}")
    if dry:
        info(f"[dry-run] Would write {dest.relative_to(root)}")
        return True
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_text(content, encoding="utf-8", newline="\n")
    ok(f"Wrote {dest.relative_to(root)}")
    return True


# ---------------------------------------------------------------------------
# File patching
# ---------------------------------------------------------------------------

def patch_gitignore(p: Project, dry: bool) -> None:
    path = p.root / ".gitignore"
    existing = path.read_text(encoding="utf-8", errors="replace") if path.is_file() else ""
    lines = {ln.strip() for ln in existing.splitlines() if ln.strip()}
    missing = [e for e in GITIGNORE_ENTRIES if e not in lines]
    if not missing:
        ok(".gitignore already covers all signing/secret patterns.")
        return
    if dry:
        info(f"[dry-run] Would append to .gitignore: {', '.join(missing)}")
        return
    prefix = "" if (not existing or existing.endswith("\n")) else "\n"
    block = prefix + "\n# Android GitHub Updater Kit (signing & secrets)\n" + "\n".join(missing) + "\n"
    path.write_text(existing + block, encoding="utf-8")
    ok(f".gitignore patched (+{len(missing)} entries).")


def write_workflow(p: Project, templates_dir: Path, dry: bool, force: bool) -> None:
    src = templates_dir / "build-head.yml"
    if not src.is_file():
        err(f"Missing template: {src}")
        return
    values = render_placeholders(p)
    content = render(src.read_text(encoding="utf-8"), values)
    if not assert_fully_rendered(content, Path(".github/workflows/build-head.yml"), p.root):
        return
    dest = p.root / ".github" / "workflows" / "build-head.yml"
    if write_text_safely(dest, content, p.root, dry, force):
        info(f"workflow -> branch: {values['BRANCH']}, apk: {values['APK_NAME']}, "
             f"keystore: {values['KEYSTORE_BASENAME']}")


def write_file_paths(p: Project, templates_dir: Path, dry: bool, force: bool) -> None:
    dest = p.root / "app" / "src" / "main" / "res" / "xml" / "file_paths.xml"
    if dest.is_file():
        text = dest.read_text(encoding="utf-8", errors="replace")
        if 'path="updates/"' in text or "path='updates/'" in text:
            ok("file_paths.xml already declares the updates/ cache-path.")
            return
        warn("file_paths.xml exists but has no `updates/` cache-path — add: "
             '<cache-path name="updates" path="updates/" />')
        return
    src = templates_dir / "file_paths.xml"
    if not src.is_file():
        err(f"Missing template: {src}")
        return
    content = src.read_text(encoding="utf-8")
    if not assert_fully_rendered(content, Path("app/src/main/res/xml/file_paths.xml"), p.root):
        return
    write_text_safely(dest, content, p.root, dry, force)


def write_updater(p: Project, templates_dir: Path, dry: bool, force: bool) -> None:
    src = templates_dir / "GitHubUpdater.kt"
    if not src.is_file():
        err(f"Missing template: {src}")
        return
    values = render_placeholders(p)
    ns_path = values["PACKAGE_NAME"].replace(".", "/")
    dest = p.root / "app" / "src" / "main" / "java" / ns_path / "updater" / "GitHubUpdater.kt"
    content = render(src.read_text(encoding="utf-8"), values)
    if not assert_fully_rendered(content, dest, p.root):
        return
    if write_text_safely(dest, content, p.root, dry, force):
        info(f"updater -> package {values['PACKAGE_NAME']}.updater, "
             f"apk: {values['APK_NAME']}")


def check_manifest(p: Project) -> None:
    dest = p.root / "app" / "src" / "main" / "AndroidManifest.xml"
    if not dest.is_file():
        warn("AndroidManifest.xml not found — skipping manifest checks.")
        return
    text = dest.read_text(encoding="utf-8", errors="replace")
    problems = []
    if "android.permission.INTERNET" not in text:
        problems.append("uses-permission INTERNET")
    if "REQUEST_INSTALL_PACKAGES" not in text:
        problems.append("uses-permission REQUEST_INSTALL_PACKAGES")
    if "FileProvider" not in text:
        problems.append("provider androidx.core.content.FileProvider block")
    if not problems:
        ok("AndroidManifest.xml has INTERNET, REQUEST_INSTALL_PACKAGES, and FileProvider.")
        return
    warn("AndroidManifest.xml is missing: " + ", ".join(problems))
    print("\n" + MANIFEST_SNIPPET + "\n")


def check_gradle(p: Project) -> None:
    if not p.gradle_file:
        return
    text = p.gradle_file.read_text(encoding="utf-8", errors="replace")
    needed = {
        "GIT_SHA": 'System.getenv("GIT_SHA")',
        "CI_VERSION_CODE": 'System.getenv("CI_VERSION_CODE")',
        "GITHUB_OWNER": 'System.getenv("GITHUB_OWNER")',
        "GITHUB_REPO": 'System.getenv("GITHUB_REPO")',
        "UPDATER_GITHUB_PAT": 'System.getenv("UPDATER_GITHUB_PAT")',
        "KEYSTORE_PATH": 'System.getenv("KEYSTORE_PATH")',
        "signingConfigs": "signingConfigs",
    }
    missing = [name for name, needle in needed.items() if needle not in text]
    if not p.build_config_enabled:
        missing.append("buildConfig = true")
    if not missing:
        ok("app/build.gradle.kts is fully wired for the updater + CI signing.")
        return
    warn("app/build.gradle.kts is missing: " + ", ".join(missing))
    if not p.build_config_enabled:
        warn("CRITICAL: without `buildFeatures { buildConfig = true }`, "
             "BuildConfig.GIT_SHA / BuildConfig.GITHUB_* will NOT compile.")
    print("\n" + GRADLE_SNIPPET.replace("REPO_NAME", p.repo) + "\n")


def preflight_checklist(p: Project) -> None:
    print("\n" + "-" * 64)
    print(" Pre-Flight Checklist")
    print("-" * 64)

    def line(is_ok: bool, label: str, hint: str = "") -> None:
        print(f"  [{'OK' if is_ok else 'WARN'}] {label}"
              + (f"  -> {hint}" if (not is_ok and hint) else ""))

    manifest = p.root / "app" / "src" / "main" / "AndroidManifest.xml"
    mtext = manifest.read_text(encoding="utf-8", errors="replace") if manifest.is_file() else ""
    line("android.permission.INTERNET" in mtext,
         "INTERNET permission in AndroidManifest.xml", "add <uses-permission> (see snippet above)")
    line("REQUEST_INSTALL_PACKAGES" in mtext,
         "REQUEST_INSTALL_PACKAGES permission in AndroidManifest.xml",
         "required to launch the APK installer")
    line("FileProvider" in mtext and "@xml/file_paths" in mtext,
         "FileProvider -> @xml/file_paths in AndroidManifest.xml",
         "required for cache-file install URIs")

    gtext = (p.gradle_file.read_text(encoding="utf-8", errors="replace")
             if p.gradle_file else "")
    line(bool(p.build_config_enabled),
         "buildConfig = true in app build.gradle",
         "BuildConfig fields won't compile without it")
    line("KEYSTORE_PATH" in gtext and "signingConfigs" in gtext,
         "signingConfigs read KEYSTORE_PATH env in app build.gradle",
         "release builds fall back to debug signing without it")

    gh = gh_cli()
    line(bool(gh), "GitHub CLI (`gh`) installed", "https://cli.github.com/ or `winget install gh`")
    authed = bool(gh) and run_ok(["gh", "auth", "status"])
    line(authed, "`gh` authenticated", "run `gh auth login` before auto-pushing secrets")

    kt = find_keytool()
    line(bool(kt), "keytool located" + (f" ({kt})" if kt else ""),
         "install JDK 17+ or Android Studio")

    print("  [REMINDER] If the phone currently has a DEBUG-signed APK installed,\n"
          "             UNINSTALL it ONCE before installing the first release-signed\n"
          "             'latest' APK — debug/release signatures cannot update in place.")
    print("-" * 64)


# ---------------------------------------------------------------------------
# keytool / gh helpers
# ---------------------------------------------------------------------------

def find_keytool() -> str | None:
    exe = "keytool.exe" if os.name == "nt" else "keytool"
    found = shutil.which(exe)
    if found:
        return found
    candidates: list[Path] = []
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidates.append(Path(java_home) / "bin" / exe)
    home = Path.home()
    if os.name == "nt":
        local = Path(os.environ.get("LOCALAPPDATA", home / "AppData" / "Local"))
        program_files = Path(os.environ.get("PROGRAMFILES", r"C:\Program Files"))
        candidates += [
            program_files / "Android" / "Android Studio" / "jbr" / "bin" / exe,
            local / "Programs" / "Android" / "Android Studio" / "jbr" / "bin" / exe,
            local / "Android" / "android-studio" / "jbr" / "bin" / exe,
        ]
        for jdk_dir in sorted(program_files.glob("Eclipse Adoptium/jdk-*"), reverse=True):
            candidates.append(jdk_dir / "bin" / exe)
        for jdk_dir in sorted(program_files.glob("Java/jdk-*"), reverse=True):
            candidates.append(jdk_dir / "bin" / exe)
    else:
        candidates += [
            Path("/usr/lib/jvm/default-java/bin/keytool"),
            Path("/usr/bin/keytool"),
            Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool"),
        ]
        candidates += sorted(Path("/usr/lib/jvm").glob("*/bin/keytool"), reverse=True)
    for c in candidates:
        if c.is_file():
            return str(c)
    return None


def default_keystore_path(p: Project) -> Path:
    return Path.home() / f"{p.repo}-keys" / p.keystore_basename


def generate_keystore(keytool: str, path: Path, alias: str,
                      store_pw: str, key_pw: str) -> tuple[bool, str]:
    """Runs keytool -genkeypair silently. Returns (success, message)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        keytool, "-genkeypair",
        "-v", "-noprompt",
        "-keystore", str(path),
        "-storetype", "JKS",
        "-alias", alias,
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "10950",
        "-storepass", store_pw,
        "-keypass", key_pw,
        "-dname", f"CN={alias}, OU=Dev, O={alias}, L=Internet, S=None, C=US",
    ]
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.SubprocessError) as e:
        return False, f"keytool failed to run: {e}"
    if proc.returncode != 0:
        return False, (proc.stderr or proc.stdout or "keytool returned an error").strip()
    return True, f"Keystore created at {path}"


def keystore_base64(path: Path) -> str:
    return base64.b64encode(path.read_bytes()).decode("ascii")


def gh_cli() -> str | None:
    return shutil.which("gh")


def push_secret(gh: str, name: str, value: str, repo: str | None = None) -> tuple[bool, str]:
    """Pipes the secret through gh's stdin — never argv, never a file."""
    cmd = [gh, "secret", "set", name]
    if repo:
        cmd += ["-R", repo]
    try:
        proc = subprocess.run(
            cmd, input=value.encode("utf-8"),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60,
        )
    except (OSError, subprocess.SubprocessError) as e:
        return False, str(e)
    if proc.returncode != 0:
        return False, (proc.stderr or b"").decode("utf-8", "replace").strip()
    return True, f"Pushed {name}"


def copy_to_clipboard(text: str) -> bool:
    data = text.encode("utf-8", "replace")
    if os.name == "nt":
        return bool(shutil.which("clip")) and \
            subprocess.run(["clip"], input=data).returncode == 0
    if sys.platform == "darwin" and shutil.which("pbcopy"):
        subprocess.run(["pbcopy"], input=data)
        return True
    if shutil.which("xclip"):
        subprocess.run(["xclip", "-selection", "clipboard"], input=data)
        return True
    return False


# ---------------------------------------------------------------------------
# CLI signing flow
# ---------------------------------------------------------------------------

def signing_flow_cli(p: Project) -> None:
    print("\n--- Signing & GitHub Secrets Setup (CLI) ---")
    keytool = find_keytool()
    if not keytool:
        warn("keytool not found (checked PATH, JAVA_HOME, Android Studio jbr, common JDK dirs).")
        warn("Install a JDK 17+ or Android Studio, then re-run with --signing-only.")
        return
    info(f"keytool: {keytool}")

    default_path = default_keystore_path(p)
    raw = input(f"  Keystore path [{default_path}]: ").strip()
    ks_path = Path(os.path.expanduser(raw)) if raw else default_path
    if p.root in ks_path.parents or ks_path.parent == p.root:
        warn("Keystore path is INSIDE the repo — move it outside. Aborted signing step.")
        return
    alias = input(f"  Key alias [{p.repo.lower()}]: ").strip() or p.repo.lower()
    store_pw = getpass.getpass("  Keystore password (input hidden): ")
    if not store_pw:
        err("Keystore password cannot be empty.")
        return
    key_pw = getpass.getpass(f"  Key password (Enter = same as keystore): ") or store_pw

    if ks_path.exists():
        ans = input(f"  Keystore already exists at {ks_path}.\n"
                    "  [U]se existing / [O]verwrite / [A]bort? [U]: ").strip().lower()
        if ans == "a":
            info("Aborted signing step — nothing touched.")
            return
        if ans == "o":
            confirm = input("  Overwrite will BREAK all previously signed installs "
                            "(they can no longer update in place). Type 'yes' to continue: ").strip()
            if confirm != "yes":
                info("Aborted signing step — existing keystore kept.")
                return
            ks_path.unlink()
            success, message = generate_keystore(keytool, ks_path, alias, store_pw, key_pw)
            if not success:
                err(message)
                return
            ok(message)
        else:
            ok("Reusing existing keystore.")
    else:
        success, message = generate_keystore(keytool, ks_path, alias, store_pw, key_pw)
        if not success:
            err(message)
            return
        ok(message)

    pat = getpass.getpass("  Optional fine-grained GitHub PAT for private-repo updates (Enter to skip): ").strip()

    b64 = keystore_base64(ks_path)
    values = {
        "KEYSTORE_BASE64": b64,
        "KEYSTORE_PASSWORD": store_pw,
        "KEY_ALIAS": alias,
        "KEY_PASSWORD": key_pw,
        "UPDATER_GITHUB_PAT": pat,
    }
    print(f"\n  Secrets ready (base64 length: {len(b64)}). Never written to disk.\n")

    gh = gh_cli()
    if gh:
        ans = input("  Push all secrets to GitHub via `gh` now? [Y/n]: ").strip().lower()
        if not ans or ans == "y":
            remote_repo = f"{p.owner}/{p.repo}" if p.owner else None
            for name in SECRET_NAMES:
                value = values[name]
                if not value:
                    info(f"Skipped {name} (empty).")
                    continue
                success, message = push_secret(gh, name, value, remote_repo)
                (ok if success else err)(message)
            return
    else:
        warn("`gh` CLI not found — install GitHub CLI or copy values manually.")

    for name in SECRET_NAMES:
        value = values[name]
        if not value:
            continue
        ans = input(f"  Copy {name} to clipboard? [y/N]: ").strip().lower()
        if ans == "y":
            copied = copy_to_clipboard(value)
            (ok if copied else warn)(f"{name}: {'copied' if copied else 'clipboard unavailable'}")


# ---------------------------------------------------------------------------
# tkinter GUI signing flow
# ---------------------------------------------------------------------------

def signing_flow_gui(p: Project) -> bool:
    """Returns True if the GUI flow was launched, False if tkinter is unavailable."""
    try:
        import tkinter as tk
        from tkinter import messagebox, ttk
    except ImportError:
        return False

    keytool = find_keytool()
    gh = gh_cli()
    default_path = str(default_keystore_path(p))
    default_alias = p.repo.lower()

    root = tk.Tk()
    root.title(f"{p.app_name} — Signing & Secrets Setup")
    root.resizable(False, False)
    pad = {"padx": 10, "pady": 4}
    frame = ttk.Frame(root, padding=12)
    frame.grid(sticky="nsew")

    ttk.Label(frame, text=f"Repo: {p.owner}/{p.repo}   Branch: {p.branch}",
              font=("Segoe UI", 10, "bold")).grid(row=0, column=0, columnspan=3,
                                                  sticky="w", **pad)

    ks_var = tk.StringVar(value=default_path)
    alias_var = tk.StringVar(value=default_alias)
    store_var = tk.StringVar()
    key_var = tk.StringVar()
    pat_var = tk.StringVar()

    ttk.Label(frame, text="Keystore path (outside repo):").grid(row=1, column=0, sticky="w", **pad)
    ttk.Entry(frame, textvariable=ks_var, width=46).grid(row=1, column=1, columnspan=2, sticky="we", **pad)

    ttk.Label(frame, text="Key alias:").grid(row=2, column=0, sticky="w", **pad)
    ttk.Entry(frame, textvariable=alias_var, width=20).grid(row=2, column=1, sticky="w", **pad)

    ttk.Label(frame, text="Keystore password:").grid(row=3, column=0, sticky="w", **pad)
    ttk.Entry(frame, textvariable=store_var, show="•", width=20).grid(row=3, column=1, sticky="w", **pad)

    ttk.Label(frame, text="Key password (blank = same):").grid(row=4, column=0, sticky="w", **pad)
    ttk.Entry(frame, textvariable=key_var, show="•", width=20).grid(row=4, column=1, sticky="w", **pad)

    ttk.Label(frame, text="GitHub PAT (optional):").grid(row=5, column=0, sticky="w", **pad)
    ttk.Entry(frame, textvariable=pat_var, show="•", width=20).grid(row=5, column=1, sticky="w", **pad)

    status_var = tk.StringVar(value=(
        f"keytool: {keytool or 'NOT FOUND'}    gh CLI: {gh or 'NOT FOUND'}"
    ))
    ttk.Label(frame, textvariable=status_var, foreground="gray").grid(
        row=6, column=0, columnspan=3, sticky="w", **pad)

    secrets: dict[str, str] = {}
    secrets_frame = ttk.LabelFrame(frame, text="GitHub Actions Secrets")
    secrets_frame.grid(row=8, column=0, columnspan=3, sticky="we", **pad)

    def refresh_secret_buttons() -> None:
        for child in secrets_frame.winfo_children():
            child.destroy()
        for i, name in enumerate(SECRET_NAMES):
            ttk.Button(
                secrets_frame, text=f"Copy {name}",
                command=lambda n=name: copy_secret(n),
            ).grid(row=i, column=0, sticky="we", padx=6, pady=3)
            ttk.Label(secrets_frame,
                      textvariable=tk.StringVar(value="(empty)" if not secrets.get(name)
                                                else f"{len(secrets[name])} chars"))\
                .grid(row=i, column=1, sticky="w", padx=6)

    def copy_secret(name: str) -> None:
        value = secrets.get(name, "")
        if not value:
            messagebox.showwarning(p.app_name, f"No value set for {name}. "
                                   "Click 'Generate & Encode' first.")
            return
        if copy_to_clipboard(value):
            status_var.set(f"{name} copied to clipboard.")
        else:
            messagebox.showinfo(p.app_name, f"Clipboard unavailable. Value length: {len(value)}")

    def do_generate() -> None:
        if not keytool:
            messagebox.showerror(p.app_name, "keytool not found. Install JDK 17+ or Android Studio.")
            return
        ks_path = Path(os.path.expanduser(ks_var.get().strip()))
        if not ks_var.get().strip():
            messagebox.showerror(p.app_name, "Keystore path is required.")
            return
        repo_root = p.root.resolve()
        try:
            resolved = ks_path.resolve()
        except OSError:
            resolved = ks_path
        if repo_root in resolved.parents or resolved.parent == repo_root:
            messagebox.showerror(p.app_name,
                                 "Keystore must live OUTSIDE the repo. "
                                 f"Suggested: {default_path}")
            return
        store_pw = store_var.get()
        if not store_pw:
            messagebox.showerror(p.app_name, "Keystore password is required.")
            return
        key_pw = key_var.get() or store_pw
        alias = alias_var.get().strip() or default_alias

        if ks_path.exists():
            choice = messagebox.askyesnocancel(
                p.app_name,
                f"Keystore already exists:\n{ks_path}\n\n"
                "YES = reuse existing keystore\n"
                "NO = overwrite (BREAKS in-place updates of previously signed installs)\n"
                "CANCEL = abort",
            )
            if choice is None:  # Cancel
                return
            if choice is False:  # Overwrite
                if not messagebox.askyesno(
                    p.app_name,
                    "Overwriting the signing key means old APKs can NEVER update to new "
                    "ones (signature mismatch — one-time uninstall required). Really overwrite?",
                ):
                    return
                try:
                    ks_path.unlink()
                except OSError as e:
                    messagebox.showerror(p.app_name, f"Could not delete keystore: {e}")
                    return
                success, message = generate_keystore(keytool, ks_path, alias, store_pw, key_pw)
                if not success:
                    messagebox.showerror(p.app_name, f"keytool failed:\n{message}")
                    return
                messagebox.showinfo(p.app_name, message)
        else:
            success, message = generate_keystore(keytool, ks_path, alias, store_pw, key_pw)
            if not success:
                messagebox.showerror(p.app_name, f"keytool failed:\n{message}")
                return
            messagebox.showinfo(p.app_name, message)

        try:
            b64 = keystore_base64(ks_path)
        except OSError as e:
            messagebox.showerror(p.app_name, f"Could not read keystore: {e}")
            return

        secrets.clear()
        secrets.update({
            "KEYSTORE_BASE64": b64,
            "KEYSTORE_PASSWORD": store_pw,
            "KEY_ALIAS": alias,
            "KEY_PASSWORD": key_pw,
            "UPDATER_GITHUB_PAT": pat_var.get().strip(),
        })
        refresh_secret_buttons()
        status_var.set(f"Keystore encoded in memory (base64, {len(b64)} chars). Nothing written in repo.")

    def do_push() -> None:
        if not gh:
            messagebox.showerror(p.app_name, "GitHub CLI (`gh`) not found on PATH.")
            return
        if not secrets:
            messagebox.showwarning(p.app_name, "Click 'Generate & Encode' first.")
            return
        if run([gh, "repo", "view", "--json", "name"]) == "":
            if not messagebox.askyesno(
                p.app_name,
                f"gh may not be authenticated or repo '{p.owner}/{p.repo}' is unreachable.\n"
                "Try running `gh auth login` first. Push anyway?",
            ):
                return
        results = []
        remote_repo = f"{p.owner}/{p.repo}" if p.owner else None
        for name in SECRET_NAMES:
            value = secrets.get(name, "")
            if not value:
                results.append(f"- {name}: skipped (empty)")
                continue
            success, message = push_secret(gh, name, value, remote_repo)
            results.append(f"- {name}: {'OK' if success else 'FAILED: ' + message}")
        status_var.set("Secret push finished.")
        messagebox.showinfo(p.app_name, "\n".join(results))

    btns = ttk.Frame(frame)
    btns.grid(row=7, column=0, columnspan=3, sticky="we", **pad)
    ttk.Button(btns, text="Generate & Encode", command=do_generate).pack(side="left", padx=4)
    ttk.Button(btns, text="Auto-Push to GitHub Secrets (via gh)",
               command=do_push).pack(side="left", padx=4)
    ttk.Button(btns, text="Close", command=root.destroy).pack(side="right", padx=4)

    refresh_secret_buttons()
    root.mainloop()
    return True


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main() -> int:
    ap = argparse.ArgumentParser(
        description="Drop-in GitHub Auto-Updater & Signing kit setup.")
    ap.add_argument("--path", "--repo", dest="path", type=Path, default=None,
                    help="Target repository path (default: auto-detect from this folder/cwd).")
    ap.add_argument("--dry-run", action="store_true",
                    help="Detect and report only; write nothing.")
    ap.add_argument("--force", action="store_true",
                    help="Overwrite existing generated files (backup as .bak first).")
    ap.add_argument("--cli", action="store_true",
                    help="Force CLI prompts instead of the tkinter GUI.")
    ap.add_argument("--no-signing", action="store_true",
                    help="Skip the interactive signing/secrets step entirely.")
    ap.add_argument("--signing-only", action="store_true",
                    help="Only run the signing/secrets step.")
    args = ap.parse_args()

    print("=" * 64)
    print(" Android GitHub Updater & Signing Kit")
    print("=" * 64)

    p = detect_project(args.path)
    if p is None:
        return 1
    print("\nDetected project metadata:")
    print(p.summary())

    templates_dir = Path(__file__).resolve().parent / "templates"

    if not args.signing_only:
        print("\nProject setup:")
        if not p.namespace:
            err("Could not detect a package namespace — cannot render GitHubUpdater.kt. "
                "Add `namespace = \"...\"` to app/build.gradle.kts and re-run.")
            return 1
        patch_gitignore(p, args.dry_run)
        write_workflow(p, templates_dir, args.dry_run, args.force)
        write_file_paths(p, templates_dir, args.dry_run, args.force)
        write_updater(p, templates_dir, args.dry_run, args.force)
        check_manifest(p)
        check_gradle(p)
        preflight_checklist(p)

    if args.dry_run:
        print("\nDry run complete — nothing was written.")
        return 0

    if args.no_signing:
        info("Signing setup skipped (--no-signing). Re-run later with --signing-only.")
        return 0

    print("\nSigning setup:")
    keytool = find_keytool()
    if not keytool:
        warn("keytool not found — install JDK 17+ or Android Studio, then run --signing-only.")
        return 0

    if not args.cli:
        try:
            if signing_flow_gui(p):
                return 0
            warn("tkinter unavailable — falling back to CLI prompts.")
        except Exception as e:  # noqa: BLE001 — GUI crash should not lose the setup work
            err(f"GUI error ({e}) — falling back to CLI prompts.")
    signing_flow_cli(p)
    return 0


if __name__ == "__main__":
    sys.exit(main())
