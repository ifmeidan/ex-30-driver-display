"""Offline tests. No calls to systemd, sudo, BlueZ or network interfaces."""
import json
import runpy
import types
import zipfile
from pathlib import Path

import pytest


@pytest.fixture
def tool(tmp_path, monkeypatch):
    module = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'pi35'))
    g = module['main'].__globals__
    test = tmp_path / 'test'
    old = tmp_path / 'production'
    (old / 'scripts').mkdir(parents=True)
    (old / 'scripts/launch.sh').write_text('exec python main.py "$@"')
    logs = test / 'logs'
    logs.mkdir(parents=True)
    props = {'ActiveState': 'active', 'WorkingDirectory': str(old), 'NRestarts': '0',
             'InvocationID': 'abc', 'ExecStart': '{ path=/usr/bin/cage ; argv[]=/usr/bin/cage -- '
             + str(old / 'scripts/launch.sh') + ' --aaos-nav ; ignore_errors=no ; }'}
    g.update(ROOT=test, RUN=test, HOME=tmp_path, MARKS=logs / 'marks.jsonl', LOG=logs,
             DROP=tmp_path / 'test.conf', LAB=logs / 'battery_lab.jsonl', APP=logs / 'app.log',
             KEY=tmp_path / 'secret.key', prop=props.get)
    return types.SimpleNamespace(**g, props=props, scope=g, old=old)


def test_config_respects_original_and_restores_only_own_file(tool):
    assert tool.base() == (tool.old, True)
    cfg = tool.config(tool.old, True, True, 'test')
    assert '--aaos-nav' in cfg and '--ble-key ' in cfg
    assert 'EX30_TEST35=1' in cfg and 'ExecStart=\nExecStart=/usr/bin/cage -- ' in cfg
    assert 'User=' not in cfg and 'rfcomm' not in cfg
    assert '--ble-key' not in tool.config(tool.old, False, False, 'test')
    tool.DROP.write_text(cfg)
    assert tool.base() == (tool.old, True)
    tool.DROP.write_text('[Service]\n')
    with pytest.raises(RuntimeError, match='Unknown drop-in'):
        tool.restore()


def test_navigation_dropin_with_relative_launcher(tool):
    tool.props["ExecStart"] = (
        "{ path=/usr/bin/cage ; argv[]=/usr/bin/cage -- ./scripts/launch.sh --aaos-nav ; "
        "ignore_errors=no ; start_time=[n/a] ; stop_time=[n/a] ; pid=0 ; code=(null) ; status=0/0 }"
    )
    assert tool.base() == (tool.old, True)
    assert tool.config(*tool.base(), True, "test").count("--aaos-nav") == 1
    drop = runpy.run_path(str(Path(__file__).resolve().parents[2] / "pi35"))["DROP"]
    assert drop.name > "zz-navigation.conf" > "90-nav-debug.conf"


@pytest.mark.parametrize("command", ["../scripts/launch.sh", "./other/launch.sh", "./scripts/custom.sh"])
def test_unrelated_relative_launcher_not_replaced(tool, command):
    tool.props["ExecStart"] = tool.props["ExecStart"].replace(str(tool.old / "scripts/launch.sh"), command)
    with pytest.raises(RuntimeError, match="Custom ExecStart"):
        tool.base()


def test_nonstandard_launch_not_replaced(tool):
    tool.props['ExecStart'] = tool.props['ExecStart'].replace('--aaos-nav', '--no-drive-log')
    with pytest.raises(RuntimeError, match='Custom flags'):
        tool.base()


@pytest.mark.parametrize('fails', [True, False])
def test_temporary_service_lifecycle(tool, monkeypatch, fails):
    def run(*args, **kw):
        assert args[0] == 'sudo'
        if args[1] == 'tee':
            args[2].write_text(kw['input'])
        elif args[1] == 'chmod':
            assert args[2:] == ('0644', tool.DROP.with_suffix('.draft'))
        elif args[1] == 'mv':
            args[2].rename(args[3])
        elif args[1] == 'unlink':
            assert args[2] == tool.DROP
            tool.DROP.unlink()
        elif args[1:] == ('systemctl', 'daemon-reload'):
            test = tool.DROP.exists()
            tool.props['WorkingDirectory'] = str(tool.RUN if test else tool.old)
            tool.props['ExecStart'] = str(tool.RUN / 'main.py') if test else 'original'
        elif args[1:] == ('systemctl', 'restart', tool.UNIT):
            if tool.DROP.exists() and not fails:
                with tool.APP.open('a') as log:
                    log.write('Modern display initialized\nlistening on 0.0.0.0:7878\n')
        else:
            assert args[1] in ['mkdir', '-v']

    original_exists = Path.exists
    monkeypatch.setattr(Path, 'exists', lambda p: str(p) == '/dev/rfcomm0' or original_exists(p))
    tool.scope.update(run=run, paths=lambda: (tool.old, True, 'python'), probe=lambda *_: None,
                      time=types.SimpleNamespace(sleep=lambda _: None), snap=lambda _: None)
    if fails:
        with pytest.raises(RuntimeError, match='Missing display'):
            tool.start(True, 'test')
    else:
        tool.start(True, 'test')
        assert tool.DROP.exists()
        tool.start(True, 'live')
        assert '--battery-screen live' in tool.DROP.read_text()
        tool.restore()
    assert not tool.DROP.exists()
    assert tool.props['WorkingDirectory'] == str(tool.old)


def test_archive_excludes_credentials_and_raw_app_logs(tool, capsys):
    tool.KEY.write_text('SECRET')
    tool.APP.write_text('2026-12-22 12:12:12,345 [bridge] INFO: connected: SECRET\n'
                        '2026-12-22 12:12:13,345 [ble] INFO: TEST35_BLE challenges=6 writes_ok=6 reads=6 rejected=0 mtu=517\n'
                        '2026-12-22 12:12:14,345 [bridge] INFO: hello v=1.0.14-internal.1 schema=1 fields=17\n')
    (tool.LOG / 'aaos_bridge_test.jsonl').write_text('SECRET')
    (tool.LOG / 'battery_lab.jsonl.1').write_text('{"mono_ms":1}\n')
    tool.LAB.write_text('{"mono_ms":2,"source":"ble"}\n{"partial":')
    tool.scope.update(out=lambda *_: '', revision=lambda: 'test')
    tool.snap('bg')
    tool.pack()
    with zipfile.ZipFile(next(tool.HOME.glob('ex30-35*.zip'))) as z:
        assert set(z.namelist()) == {'events.txt', 'marks.jsonl', 'revision.txt', 'battery_lab.jsonl'}
        assert all(b'SECRET' not in z.read(k) for k in z.namelist())
        assert b'writes_ok=6' in z.read('events.txt')
        assert b'1.0.14-internal.1' in z.read('events.txt')
        assert json.loads(z.read('marks.jsonl'))['phase'] == 'bg'
        assert len(z.read('battery_lab.jsonl').splitlines()) == 2
    assert 'SECRET' not in capsys.readouterr().out
