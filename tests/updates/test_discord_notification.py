import contextlib
import io
import json
import os
from pathlib import Path
import re
import tempfile
import textwrap
from types import SimpleNamespace
import unittest
from unittest.mock import patch


WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/discord-release.yml"
SCRIPT = textwrap.dedent(WORKFLOW.read_text().split("          python3 - <<'PY'\n", 1)[1].rsplit("          PY", 1)[0])
APP_WORKFLOW = WORKFLOW.with_name("android.yml")


class AppNotificationRoutingTest(unittest.TestCase):
    def setUp(self):
        workflow = APP_WORKFLOW.read_text()
        self.job = re.split(r"\n  \S", workflow.split("\n  notify-release:\n", 1)[1], maxsplit=1)[0]
        condition = next(line.strip()[4:] for line in self.job.splitlines() if line.strip().startswith("if: "))
        # Evaluate the workflow's boolean condition with GitHub-like contexts.
        self.condition = condition.replace("&&", " and ").replace("||", " or ") \
            .replace("needs.build-and-unit-test", "needs.build")

    def should_notify(self, event, tag, notify="", repository="nolbo/TERM"):
        contexts = dict(
            github=SimpleNamespace(repository=repository, event_name=event),
            needs=SimpleNamespace(build=SimpleNamespace(outputs=SimpleNamespace(release_tag=tag))),
            inputs=SimpleNamespace(notify=notify),
        )
        return eval(self.condition, {"__builtins__": {}}, contexts)

    def test_every_published_app_channel_notifies_even_with_legacy_false_input(self):
        for channel in ("main", "dev"):
            for event in ("push", "workflow_dispatch"):
                for notify in ("", False, True):
                    with self.subTest(channel=channel, event=event, notify=notify):
                        self.assertTrue(self.should_notify(event, channel + "-" + "1" * 40, notify))

    def test_legacy_notify_input_is_still_accepted_by_manual_dispatch(self):
        dispatch = APP_WORKFLOW.read_text().split("  workflow_dispatch:\n", 1)[1].split("\npermissions:", 1)[0]
        legacy_input = dispatch.split("      notify:\n", 1)[1]
        self.assertIn("        type: boolean\n", legacy_input)

    def test_runs_without_a_published_tag_and_other_repositories_do_not_notify(self):
        for event in ("push", "workflow_dispatch", "pull_request"):
            for notify in (False, True):
                with self.subTest(event=event, notify=notify):
                    self.assertFalse(self.should_notify(event, "", notify))
                    self.assertFalse(self.should_notify(event, "main-" + "1" * 40, notify, "fork/TERM"))

    def test_notification_waits_for_publication_and_forwards_its_exact_tag(self):
        self.assertIn("    needs: build-and-unit-test\n", self.job)
        self.assertIn("    uses: ./.github/workflows/discord-release.yml\n", self.job)
        self.assertIn("      release_tag: ${{ needs.build-and-unit-test.outputs.release_tag }}", self.job)


class Response(io.BytesIO):
    status = 200


class DiscordNotificationTest(unittest.TestCase):
    def notify(self, event, tag="", release=None):
        calls = []

        def urlopen(request, **kwargs):
            calls.append(request)
            if request.get_method() == "GET":
                return Response(json.dumps(release).encode())
            return Response(b"{}")

        with tempfile.TemporaryDirectory() as directory:
            event_file = Path(directory) / "event.json"
            event_file.write_text(json.dumps(event))
            environment = dict(TERM_RELEASE_TAG=tag, GH_TOKEN="github-fixture",
                               DISCORD_BOT_TOKEN="discord-fixture", DISCORD_CHANNEL_ID="1234",
                               GITHUB_REPOSITORY="nolbo/TERM", GITHUB_EVENT_PATH=str(event_file))
            with patch.dict(os.environ, environment), patch("urllib.request.urlopen", side_effect=urlopen), \
                    contextlib.redirect_stdout(io.StringIO()):
                try:
                    exec(compile(SCRIPT, str(WORKFLOW), "exec"), {})
                except RuntimeError as error:
                    return calls, error
        return calls, None

    def release(self, channel="main", **overrides):
        tag = channel + "-" + "1" * 40
        return dict(tag_name=tag, name=f"1.1.0+{channel}.1000087.111111111111",
                    body="한국어 출시 안내", html_url=f"https://github.com/nolbo/TERM/releases/tag/{tag}",
                    prerelease=channel == "dev", draft=False, **overrides)

    def test_manual_recovery_fetches_exact_release_and_sends_channel_specific_notes(self):
        for channel in ("main", "dev"):
            with self.subTest(channel=channel):
                release = self.release(channel)
                calls, error = self.notify({}, tag=release["tag_name"], release=release)
                self.assertIsNone(error)
                self.assertEqual(len(calls), 2)
                self.assertEqual(calls[0].full_url, "https://api.github.com/repos/nolbo/TERM/releases/tags/" + release["tag_name"])
                self.assertEqual(calls[1].full_url, "https://discord.com/api/v10/channels/1234/messages")
                payload = json.loads(calls[1].data)
                embed = payload["embeds"][0]
                self.assertEqual(embed["title"], ("[Pre-release] " if channel == "dev" else "") + release["name"])
                self.assertEqual(embed["description"], release["body"])
                self.assertEqual(embed["url"], release["html_url"])
                self.assertEqual(embed["fields"][1]["value"], release["tag_name"])
                self.assertEqual(payload["allowed_mentions"], {"parse": []})

    def test_published_release_event_still_sends_its_notes(self):
        for channel in ("main", "dev"):
            with self.subTest(channel=channel):
                release = self.release(channel)
                calls, error = self.notify({"release": release})
                self.assertIsNone(error)
                self.assertEqual(len(calls), 1)
                embed = json.loads(calls[0].data)["embeds"][0]
                self.assertEqual(embed["description"], release["body"])
                self.assertEqual(embed["title"], ("[Pre-release] " if channel == "dev" else "") + release["name"])

    def test_draft_or_mismatched_release_is_rejected_before_discord(self):
        for change in ({"draft": True}, {"tag_name": "another-tag"}):
            with self.subTest(change=change):
                release = self.release()
                tag = release["tag_name"]
                release.update(change)
                calls, error = self.notify({}, tag=tag, release=release)
                self.assertIsInstance(error, RuntimeError)
                self.assertEqual(len(calls), 1)
                self.assertEqual(calls[0].get_method(), "GET")

    def test_missing_release_never_sends_a_test_message(self):
        calls, error = self.notify({})
        self.assertIsInstance(error, RuntimeError)
        self.assertEqual(calls, [])


if __name__ == "__main__":
    unittest.main()
