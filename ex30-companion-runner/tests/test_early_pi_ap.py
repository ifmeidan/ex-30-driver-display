"""Offline boot trial. Never use the real network, systemd or a privileged path."""
import subprocess
from types import SimpleNamespace
import pytest

from scripts import early_pi_ap as trial

BOOT = '1c742fd2-646b-4ed1-8b87-b8560b0ab52d'
PROFILE = 'f89211b4-8b22-47ee-8326-d657387d71e8'


@pytest.fixture
def env(monkeypatch, tmp_path):
    case = SimpleNamespace(now=11, mode='ap', enabled='enabled', states=['30 (disconnected)'],
                           requests=[], system=[], delay=0)
    def nm(*args):
        if args[-1] == trial.PROFILE:
            return f'{PROFILE}\nwlan0\nyes\n{case.mode}\nwpa-psk\nshared'
        if args == ('radio', 'wifi'):
            return case.enabled
        if 'device' in args:
            case.now += case.delay
            state = case.states.pop(0) if len(case.states) > 1 else case.states[0]
            if state is None:
                raise subprocess.CalledProcessError(10, 'nmcli')
            return state
        assert args == ('--wait','0','connection','up','uuid',PROFILE,'ifname','wlan0')
        case.requests.append(case.now)
    monkeypatch.setattr(trial, 'nm', nm)
    monkeypatch.setattr(trial, 'time', SimpleNamespace(
        monotonic=lambda: case.now, sleep=lambda x: setattr(case, 'now', case.now+x)))
    monkeypatch.setattr(trial, 'subprocess', SimpleNamespace(
        CalledProcessError=subprocess.CalledProcessError,
        run=lambda args, check: case.system.append(args[1])))
    for name in ('ARMED', 'BOOT_ID', 'UNIT', 'HELPER'):
        monkeypatch.setattr(trial, name, tmp_path / name)
    trial.BOOT_ID.write_text(BOOT)
    return case


def test_arm_never_activates_in_current_boot_and_tries_only_once(env):
    trial.configure(True)
    assert env.system == ['enable'] and env.requests == []
    assert trial.trial() == 'current boot' and trial.ARMED.exists()
    env.states = [None, '20 (unavailable)', '30 (disconnected)']
    trial.BOOT_ID.write_text(BOOT[::-1])
    assert trial.trial() == 'requested'
    assert env.requests == [11.5] and not trial.ARMED.exists()
    assert 'ConditionPathExists=' in trial.CONFIG and 'Type=exec' in trial.CONFIG
    assert 'RuntimeMaxSec=15' in trial.CONFIG


@pytest.mark.parametrize('state', ['10', '40', '50', '70', '100 (connected)', '110', '120', 'unknown'])
def test_does_not_switch_busy_or_unmanaged_interfaces(env, state):
    env.states = [state]
    assert trial.attempt(PROFILE) == 'busy' and not env.requests


def test_ignores_disabled_wifi_or_changed_profile(env):
    assert trial.attempt('different') == 'skipped'
    env.enabled = 'disabled'
    assert trial.attempt(PROFILE) == 'skipped'
    env.mode = 'infrastructure'
    with pytest.raises(ValueError):
        trial.configure(True)
    assert env.requests == env.system == []


@pytest.mark.parametrize('start,state,latency', [(12,None,0), (12,'20',0), (44.5,'30',2)])
def test_wait_is_bounded_and_late_read_never_takes_over(env, start, state, latency):
    env.now, env.states, env.delay = start, [state], latency
    assert trial.attempt(PROFILE) == 'timeout'
    assert env.now <= start+6 and not env.requests


def test_unrelated_files_and_symlinks_never_replaced_or_removed(env, tmp_path):
    other = tmp_path / 'other'
    other.write_text('original')
    trial.UNIT.symlink_to(other)
    for arm in [True, False]:
        with pytest.raises(ValueError):
            trial.configure(arm)
    assert env.system == [] and other.read_text() == 'original'


def test_remove_does_not_change_active_network(env, monkeypatch):
    trial.configure(True)
    # Pretend this test's private temporary files are owned by root.
    monkeypatch.setattr(trial, 'owned_regular', lambda path: path.is_file())
    trial.configure(False)
    assert env.system == ['enable','disable','daemon-reload']
    assert not any(p.exists() for p in [trial.HELPER, trial.ARMED, trial.UNIT])
    assert not env.requests
