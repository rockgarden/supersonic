# -*- coding: utf-8 -*-
"""Single-source Markdown+Front-Matter prompt loader shared with Java PromptRegistry.

Reads the exact same ``common/src/main/resources/prompts`` directory used by the Java
backend, supporting:
- layered resolution:
  1. ``override_dir/profiles/{profile}/**/*.md``
  2. ``override_dir/default/**/*.md``
  3. ``builtin_dir/profiles/{profile}/**/*.md``
  4. ``builtin_dir/default/**/*.md``
- identical normalization and 8-char SHA-256 content hash as ``PromptMarkdownParser.java``
- zero third-party dependencies (standard library only)
"""

from __future__ import print_function

import hashlib
import os
import re
from pathlib import Path

DEFAULT_PROFILE = "default"
BASE_DIR = Path(__file__).resolve().parent
REPO_ROOT = BASE_DIR.parents[1]
BUILTIN_PROMPTS_DIR = REPO_ROOT / "common" / "src" / "main" / "resources" / "prompts"

_PLACEHOLDER_RE = re.compile(r"\{\{([^{}]+)\}\}")


def short_sha256(text):
    return hashlib.sha256((text or "").encode("utf-8")).hexdigest()[:8]


def _parse_inline_list(raw):
    inner = raw.strip()
    if inner.startswith("[") and inner.endswith("]"):
        inner = inner[1:-1].strip()
    if not inner:
        return []
    items = []
    for part in inner.split(","):
        token = part.strip()
        if (token.startswith('"') and token.endswith('"')) or (
            token.startswith("'") and token.endswith("'")
        ):
            token = token[1:-1]
        if token:
            items.append(token)
    return items


def _strip_quotes(value):
    value = value.strip()
    if len(value) >= 2 and (
        (value[0] == '"' and value[-1] == '"')
        or (value[0] == "'" and value[-1] == "'")
    ):
        return value[1:-1]
    return value


def _parse_front_matter(yaml_text):
    """Minimal YAML subset parser matching the prompt Front-Matter schema (no PyYAML required)."""
    meta = {
        "variables": {"required": [], "optional": [], "literals": []},
        "outputContract": {},
    }
    current_section = None
    for raw_line in yaml_text.split("\n"):
        if not raw_line.strip() or raw_line.lstrip().startswith("#"):
            continue
        indent = len(raw_line) - len(raw_line.lstrip(" "))
        line = raw_line.strip()
        if ":" not in line:
            continue
        key, val = line.split(":", 1)
        key = key.strip()
        val = val.strip()
        if indent == 0:
            if val == "":
                current_section = key
                if key not in meta:
                    meta[key] = {}
            else:
                current_section = None
                if val.startswith("[") and val.endswith("]"):
                    meta[key] = _parse_inline_list(val)
                else:
                    meta[key] = _strip_quotes(val)
        elif current_section in ("variables", "outputContract"):
            if current_section == "variables":
                meta["variables"][key] = _parse_inline_list(val)
            else:
                meta["outputContract"][key] = _strip_quotes(val)
    return meta


def parse_prompt_markdown(raw_content, source, location, inferred_profile=DEFAULT_PROFILE):
    normalized = raw_content.replace("\r\n", "\n").replace("\r", "\n")
    if normalized.startswith("\ufeff"):
        normalized = normalized[1:]
    if not normalized.startswith("---\n"):
        raise ValueError("Prompt file must start with YAML front-matter '---': %s" % location)

    closing_idx = -1
    search_from = 3
    while search_from < len(normalized):
        candidate = normalized.find("\n---", search_from)
        if candidate < 0:
            break
        after = candidate + 4
        if after == len(normalized) or normalized[after] == "\n":
            closing_idx = candidate
            break
        search_from = after
    if closing_idx < 0:
        raise ValueError("Prompt file missing closing front-matter '---': %s" % location)

    yaml_part = normalized[4:closing_idx]
    body_start = closing_idx + 4
    if body_start < len(normalized) and normalized[body_start] == "\n":
        body_start += 1
    body = normalized[body_start:]
    if body.endswith("\n"):
        body = body[:-1]

    meta = _parse_front_matter(yaml_part)
    prompt_id = meta.get("id")
    if not prompt_id:
        raise ValueError("Missing front-matter 'id' in %s" % location)

    profile = meta.get("profile") or inferred_profile or DEFAULT_PROFILE
    content_hash = short_sha256(body)
    variables = meta.get("variables") or {}
    return {
        "id": prompt_id,
        "name": meta.get("name"),
        "description": meta.get("description"),
        "module": meta.get("module"),
        "scope": meta.get("scope"),
        "profile": profile,
        "revision": int(meta.get("revision") or 1),
        "requiredVariables": list(variables.get("required") or []),
        "optionalVariables": list(variables.get("optional") or []),
        "literalPlaceholders": list(variables.get("literals") or []),
        "template": body,
        "source": source,
        "location": location,
        "contentHash": content_hash,
        "fingerprint": "%s@%s:%s#%s" % (prompt_id, profile, source.lower(), content_hash),
    }


def _scan_dir(root_dir, subdir, source, inferred_profile, prefix):
    results = {}
    target = Path(root_dir) / subdir
    if not target.is_dir():
        return results
    for md_file in sorted(target.rglob("*.md")):
        rel = md_file.relative_to(root_dir).as_posix()
        raw = md_file.read_text(encoding="utf-8")
        definition = parse_prompt_markdown(
            raw, source=source, location="%s%s" % (prefix, rel),
            inferred_profile=inferred_profile,
        )
        results[definition["id"]] = definition
    return results


class PromptStore(object):
    """Layered prompt store mirroring Java PromptRegistry."""

    def __init__(self, builtin_dir=BUILTIN_PROMPTS_DIR, override_dir=None):
        self.builtin_dir = Path(builtin_dir)
        self.override_dir = Path(override_dir) if override_dir else None
        self.builtin_defaults = _scan_dir(
            self.builtin_dir, "default", "BUILTIN_DEFAULT", DEFAULT_PROFILE, "")
        self.builtin_profiles = self._scan_profiles(
            self.builtin_dir, "BUILTIN_PROFILE", "")
        self.external_defaults = {}
        self.external_profiles = {}
        if self.override_dir and self.override_dir.is_dir():
            self.external_defaults = _scan_dir(
                self.override_dir, "default", "EXTERNAL_DEFAULT", DEFAULT_PROFILE, "external:")
            self.external_profiles = self._scan_profiles(
                self.override_dir, "EXTERNAL_PROFILE", "external:")

    @staticmethod
    def _scan_profiles(root_dir, source, prefix):
        profiles = {}
        profiles_dir = Path(root_dir) / "profiles"
        if not profiles_dir.is_dir():
            return profiles
        for profile_dir in sorted(p for p in profiles_dir.iterdir() if p.is_dir()):
            profile_name = profile_dir.name
            profiles[profile_name] = _scan_dir(
                root_dir, os.path.join("profiles", profile_name),
                source, profile_name, prefix,
            )
        return profiles

    def available_profiles(self):
        names = {DEFAULT_PROFILE}
        names.update(self.builtin_profiles.keys())
        names.update(self.external_profiles.keys())
        return sorted(names)

    def resolve(self, prompt_id, profile=DEFAULT_PROFILE):
        eff_profile = (profile or DEFAULT_PROFILE).strip() or DEFAULT_PROFILE
        if eff_profile != DEFAULT_PROFILE:
            ext_p = self.external_profiles.get(eff_profile, {}).get(prompt_id)
            if ext_p:
                return ext_p
        if prompt_id in self.external_defaults:
            return self.external_defaults[prompt_id]
        if eff_profile != DEFAULT_PROFILE:
            bi_p = self.builtin_profiles.get(eff_profile, {}).get(prompt_id)
            if bi_p:
                return bi_p
        if prompt_id in self.builtin_defaults:
            return self.builtin_defaults[prompt_id]
        raise KeyError("Prompt not found: %s (profile=%s)" % (prompt_id, eff_profile))

    def validate_all(self):
        errors = []
        all_defs = list(self.builtin_defaults.values()) + list(self.external_defaults.values())
        for by_id in list(self.builtin_profiles.values()) + list(self.external_profiles.values()):
            all_defs.extend(by_id.values())
        for definition in all_defs:
            required = set(definition["requiredVariables"])
            optional = set(definition["optionalVariables"])
            literals = set(definition["literalPlaceholders"])
            declared = required | optional | literals
            found = {m.group(1).strip() for m in _PLACEHOLDER_RE.finditer(definition["template"])}
            for ph in sorted(found - declared):
                errors.append("Undeclared placeholder '{{%s}}' in %s" % (ph, definition["location"]))
            for req in sorted(required - found):
                errors.append("Missing required placeholder '{{%s}}' in %s" % (req, definition["location"]))
        return errors


def render_template(template, variables, literal_placeholders=None):
    literals = set(literal_placeholders or ())
    safe_vars = variables or {}

    def _replace(match):
        key = match.group(1).strip()
        if key in literals:
            return match.group(0)
        if key in safe_vars:
            val = safe_vars[key]
            return "" if val is None else str(val)
        return match.group(0)

    return _PLACEHOLDER_RE.sub(_replace, template or "")
