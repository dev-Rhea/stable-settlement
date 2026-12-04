"""Run with python3 -m unittest discover -s deploy/tests -v (Linux)."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

DEPLOY = Path(__file__).resolve().parents[1]


class DeploymentScriptsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.repo = self.root / 'repo'
        shutil.copytree(DEPLOY, self.repo / 'deploy')
        self.app = self.root / 'app'
        self.app.mkdir()
        (self.app / '.env.prod').write_text('IMAGE_REGISTRY=local/test\nIMAGE_TAG=sha-1111111\n')
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.calls = self.root / 'calls'
        self.calls.touch()
        self.env = dict(os.environ, APP_DIR=str(self.app), GRADLE_CACHE=str(self.root / 'cache'),
                        PATH=f'{self.bin}:{os.environ["PATH"]}', CALLS=str(self.calls),
                        OVERRIDE_CAPTURE=str(self.root / 'override.yml'),
                        IMAGE_TAGS='sha-4444444\nsha-3333333\nsha-2222222\nsha-1111111')
        (self.bin / 'docker').write_text('''#!/usr/bin/env bash
set -eu
printf '%s\\n' "$*" >> "$CALLS"
for arg in "$@"; do
  if [[ "$arg" == *.yml && -f "$arg" && "$arg" != docker-compose.prod.yml ]]; then
    cp "$arg" "$OVERRIDE_CAPTURE"
  fi
done
case "$*" in
  'image ls '*) printf '%s\\n' "${IMAGE_TAGS:-}" ;;
  'image inspect mysql:8.0') [[ "${MISSING_INFRA:-false}" != true ]] ;;
  'image inspect '*) [[ "${MISSING_IMAGE:-false}" != true ]] ;;
  'compose '*config*'--images '*) printf '%s\\n' mysql:8.0 redis:7.4-alpine apache/kafka:3.8.1 local/test/payment-service:sha-2222222 local/test/mock-pg-server:sha-2222222 local/test/reconciliation-batch:sha-2222222 local/test/settlement-processor:sha-2222222 ;;
  'compose '*config*) [[ "${BAD_CONFIG:-false}" != true ]] ;;
  'compose '*up*) [[ "${FAIL_UP:-false}" != true ]] ;;
  'run '*)
    for arg in "$@"; do
      if [[ "$arg" == *:/workspace ]]; then
        repo="${arg%:/workspace}"
        for module in payment-service-java mockpg reconciliation-batch; do
          mkdir -p "$repo/$module/build/libs"
          touch "$repo/$module/build/libs/app.jar"
        done
      fi
    done ;;
esac
''')
        (self.bin / 'docker').chmod(0o755)
        self.git('init', '-q')
        self.git('config', 'user.name', 'Deployment Test')
        self.git('config', 'user.email', 'deploy@example.invalid')
        self.git('add', '.')
        self.git('commit', '-qm', 'fixture')

    def git(self, *args):
        return subprocess.run(['git', '-C', str(self.repo), *args], check=True,
                              capture_output=True, text=True).stdout.strip()

    def build(self, *args, **env):
        return subprocess.run(['bash', str(self.repo / 'deploy/scripts/build-and-deploy.sh'), *args],
                              env=dict(self.env, **env), capture_output=True, text=True)

    def deploy(self, *args, **env):
        shutil.copytree(self.repo / 'deploy/scripts', self.app / 'scripts', dirs_exist_ok=True)
        return subprocess.run(['bash', str(self.app / 'scripts/deploy.sh'), *args],
                              env=dict(self.env, **env), capture_output=True, text=True)

    def test_no_pull_rejects_missing_local_app_before_changing_tag(self):
        result = self.deploy('sha-2222222', '--no-pull', MISSING_IMAGE='true')
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn('IMAGE_TAG=sha-1111111', (self.app / '.env.prod').read_text())
        self.assertNotIn('up -d', self.calls.read_text())

    def test_no_pull_overrides_latest_policy_and_leaves_infra_pull_available(self):
        result = self.deploy('latest', '--no-pull')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn('batch pull', self.calls.read_text())
        # Inspect the actual override passed to Compose before its EXIT cleanup.
        override = (self.root / 'override.yml').read_text()
        self.assertEqual(override.count('pull_policy: never'), 4)
        for service in ('payment-service', 'mock-pg-server', 'reconciliation-batch', 'settlement-processor'):
            self.assertIn(f'  {service}:', override)
        self.assertNotIn('  mysql:', override)

    def test_first_deploy_allows_missing_infrastructure(self):
        result = self.deploy('sha-2222222', '--no-pull', MISSING_INFRA='true')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn('image inspect mysql:8.0', self.calls.read_text())

    def test_build_rejects_untracked_source(self):
        (self.repo / 'new-source.java').write_text('class NewSource {}')
        result = self.build()
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertNotIn('run --rm', self.calls.read_text())

    def test_dirty_tree_is_rejected_before_pull(self):
        script = self.repo / 'deploy/scripts/deploy.sh'
        script.write_text(script.read_text() + '\n# server edit\n')
        (self.bin / 'git').write_text('#!/usr/bin/env bash\nif [[ "$1" == pull ]]; then echo pull >> "$CALLS"; exit 0; fi\nexec ' + shutil.which('git') + ' "$@"\n')
        (self.bin / 'git').chmod(0o755)
        result = self.build('--pull')
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertNotIn('pull', self.calls.read_text())

    def test_failed_start_preserves_previous_tag(self):
        result = self.deploy('sha-2222222', '--no-pull', FAIL_UP='true')
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn('IMAGE_TAG=sha-1111111', (self.app / '.env.prod').read_text())

    def test_invalid_retention_fails_before_build(self):
        result = self.build(KEEP_IMAGES='0')
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertNotIn('run --rm', self.calls.read_text())

    def test_empty_old_images_does_not_fail_successful_deployment(self):
        result = self.build(IMAGE_TAGS='')
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_retention_preserves_complete_successful_releases(self):
        (self.app / '.local-image-releases').write_text('sha-1111111\nsha-2222222\nsha-3333333\n')
        result = self.build(IMAGE_TAGS='sha-1111111\nsha-3333333\nsha-2222222\nsha-4444444')
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.calls.read_text()
        for service in ('payment-service', 'mock-pg-server', 'reconciliation-batch', 'settlement-processor'):
            self.assertIn(f'image rm local/test/{service}:sha-1111111', calls)
            self.assertNotIn(f'image rm local/test/{service}:sha-2222222', calls)
            self.assertNotIn(f'image rm local/test/{service}:sha-3333333', calls)

    def test_failed_deployment_does_not_prune_or_record_release(self):
        history = self.app / '.local-image-releases'
        history.write_text('sha-1111111\n')
        result = self.build(FAIL_UP='true')
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(history.read_text(), 'sha-1111111\n')
        self.assertNotIn('image rm ', self.calls.read_text())

    def test_default_deploy_still_pulls_batch_and_services(self):
        result = self.deploy('sha-2222222')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('--profile batch pull', self.calls.read_text())


if __name__ == '__main__':
    unittest.main()
