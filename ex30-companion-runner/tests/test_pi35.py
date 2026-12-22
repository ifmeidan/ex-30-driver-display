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
    cfg = tool.config(tool.old, True, True)
    assert '--aaos-nav' in cfg and '--ble-key ' in cfg
    assert 'EX30_TEST35=1' in cfg and 'ExecStart=\nExecStart=/usr/bin/cage -- ' in cfg
    assert 'User=' not in cfg and 'rfcomm' not in cfg
    assert '--ble-key' not in tool.config(tool.old, False, False)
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
    assert tool.config(*tool.base(), True).count("--aaos-nav") == 1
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
            tool.start(True)
    else:
        tool.start(True)
        assert tool.DROP.exists()
        tool.start(False)
        assert '--battery-screen' not in tool.DROP.read_text()
        assert '--ble-key' not in tool.DROP.read_text()
        tool.restore()
    assert not tool.DROP.exists()
    assert tool.props['WorkingDirectory'] == str(tool.old)


@pytest.mark.parametrize('offset_ms, fresh', [(0, True), (1, True), (-1, False), (8000, False)])
def test_snap_dates_samples_after_reading_live_log(tool, offset_ms, fresh):
    tool.props.update(WorkingDirectory=str(tool.RUN), ExecStart=str(tool.RUN / 'main.py'))
    clock = types.SimpleNamespace(monotonic=lambda: 100., time=tool.time.time,
                                  strftime=tool.time.strftime)

    def rows():
        # The display can write while snap reads the service state and logs.
        clock.monotonic = lambda: (100226 + offset_ms) / 1000
        yield dict(mono_ms=100226, source='tcp', read='4803', ok=True)

    tool.scope.update(time=clock, lab_rows=rows, out=lambda *_: '')
    tool.snap('mixed')
    mark = json.loads(tool.MARKS.read_text())
    assert mark['lab_age_s'] == offset_ms / 1000
    assert (mark.get('source') == 'tcp') is fresh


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


@pytest.mark.parametrize("legacy", [False, True])
def test_private_runtime_directory(tool, monkeypatch, legacy):
    # A previous invocation may have already created a root-only drop-in directory.
    previous = tool.DROP.with_name('99-ex30-test35.conf')
    selected = previous if legacy else tool.DROP
    data = {}
    real_stat, real_read = Path.lstat, Path.read_text

    def lstat(path):
        if path in (tool.DROP, previous):
            raise PermissionError(path)
        return real_stat(path)

    def read(path, *args, **kw):
        if path in (tool.DROP, previous):
            raise PermissionError(path)
        return real_read(path, *args, **kw)

    def run(*args, **kw):
        assert args[0] == 'sudo'
        if args[1] == 'ls':
            return types.SimpleNamespace(stdout='\n'.join(path.name for path in data))
        if args[1] == 'stat':
            assert args[-1] in data
            return types.SimpleNamespace(stdout='81a4\n')
        if args[1] == 'cat':
            return types.SimpleNamespace(stdout=data[args[-1]])
        if args[1] == 'unlink':
            del data[args[-1]]
            return
        assert args[1] in ('-v', 'systemctl')

    tool.scope.update(run=run, LEGACY_DROP=previous, time=types.SimpleNamespace(sleep=lambda _: None))
    monkeypatch.setattr(Path, 'lstat', lstat)
    monkeypatch.setattr(Path, 'read_text', read)
    tool.select_drop()
    assert tool.base() == (tool.old, True)
    data[selected] = tool.config(tool.old, True, True)
    tool.select_drop()
    assert tool.scope['DROP'] == selected
    assert tool.base() == (tool.old, True)
    tool.restore()
    assert not data


def test_runtime_symlink_is_not_a_test_override(tool):
    tool.DROP.symlink_to(tool.old / 'scripts/launch.sh')
    with pytest.raises(RuntimeError, match='link'):
        tool.restore()


def test_no_drop_in_probe_at_load_or_snap(monkeypatch, tmp_path):
    original = Path.stat

    def stat(path, *args, **kw):
        if str(path).startswith('/run/systemd/'):
            raise PermissionError(path)
        return original(path, *args, **kw)

    monkeypatch.setattr(Path, 'stat', stat)
    mod = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'pi35'))
    props = dict(ActiveState='active', WorkingDirectory=str(mod['RUN']),
                 ExecStart=str(mod['RUN'] / 'main.py'), NRestarts='0')
    mod['snap'].__globals__.update(prop=props.get, out=lambda *_: '', LOG=tmp_path,
                                    MARKS=tmp_path / 'marks', APP=tmp_path / 'app', LAB=tmp_path / 'lab')
    mod['snap']('wifi')
    assert json.loads((tmp_path / 'marks').read_text())['test_active']
