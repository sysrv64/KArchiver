#!/usr/bin/env python3
"""Run from any directory with a JDK 21 on PATH. No Android permissions or private files."""
from pathlib import Path
import hashlib, tempfile, subprocess, random, zipfile
root=Path(__file__).resolve().parent
src=root.parent.parent/'app/src/downloadsLab19/java/dev/samy/downloads'
def sha(b):return hashlib.sha256(b).hexdigest()
def call(action,fault='',rc=0):
    p=subprocess.run(['java','-cp',str(classes),'dev.samy.downloads.Host',action,fault],cwd=work,capture_output=True,text=True)
    assert p.returncode==rc,(action,fault,p.stdout,p.stderr)
    if rc==1:assert 'Exception' in p.stderr and 'AssertionError' not in p.stderr,p.stderr
    if rc==91:print('INTERRUPT',fault)
    if p.stdout: print(p.stdout.strip())
    return p.stdout
def check_held(f,action,mutate):
    old=f.read_bytes()
    f.write_bytes(mutate(old))
    def snapshot():return {p:sha(p.read_bytes()) for p in work.rglob('*') if p.is_file()}
    before=snapshot()
    call(action,rc=1)
    assert snapshot()==before
    f.write_bytes(old)
    print('UNCHANGED on mismatch',action,f.name)
def flip(b):return bytes([b[0]^1])+b[1:]
def verify(i):
    with zipfile.ZipFile(archive) as z:
        assert z.namelist()==names[:i] and z.testzip() is None
        for name in z.namelist():assert sha(z.read(name))==hashes[name]
    assert archive.stat().st_ino==ino and (out/names[-1]).read_bytes()==b'keep'
    assert len(list(out.iterdir()))==1+len(names)-i
    for name in names[i:]:
        path,=out.glob('K19-*-'+name)
        assert sha(path.read_bytes())==hashes[name]
        print('SHA256',name,hashes[name])
    print('STANDARD ZIP',archive.stat().st_size,'bytes, entries:',i,sha(archive.read_bytes()))
with tempfile.TemporaryDirectory() as td:
    t=Path(td);classes=t/'classes';classes.mkdir()
    subprocess.run(['javac','-d',str(classes),str(root/'Host.java'),*[str(src/(x+'.java')) for x in ('Bits','ZipIndex','DownloadJob')]],check=True)
    work=t/'run';work.mkdir();out=work/'out';out.mkdir();(work/'journal').mkdir()
    state=work/'journal/downloads19.state'
    archive=work/'archive.zip'
    rng=random.Random(1901)
    with zipfile.ZipFile(archive,'w') as z:
        for i in range(5):
            z.writestr('unit%d.bin'%i,rng.randbytes(68003+i),compress_type=8 if i%2==0 else 0)
    with zipfile.ZipFile(archive) as z:names=z.namelist();hashes={n:sha(z.read(n)) for n in names}
    ino=archive.stat().st_ino
    (out/names[-1]).write_bytes(b'keep')
    verify(len(names));call('select-owned')
    assert b'srcGrant=true' in state.read_bytes() and b'dirGrant=' not in state.read_bytes()
    call('folder-owned')
    assert b'srcGrant=true' in state.read_bytes() and b'dirGrant=true' in state.read_bytes()
    check_held(archive,'publish',flip)
    check_held(state,'publish',flip)
    call('publish','mid-output',91)
    last,=out.glob('K19-*')
    check_held(last,'publish',flip)
    assert 'PAYLOAD_START_READS 2' in call('publish-metered')
    check_held(last,'cut',flip)
    check_held(archive,'cut',flip)
    check_held(state,'cut',flip)
    call('cut','mid-patch',91)
    check_held(archive,'cut',flip)
    check_held(state,'cut',flip)
    check_held(last,'cut',flip)
    call('cut');verify(len(names)-1)
    check_held(last,'publish',flip)
    for i in reversed(range(len(names)-1)):
        if i==3:
            call('publish','after-output-sync',91)
            # This complete but uncheckpointed output must be verified and
            # fsynced again, without decoding a second time just to append zero.
            assert 'PAYLOAD_START_READS 1' in call('publish-metered')
        else:
            assert 'PAYLOAD_START_READS 2' in call('publish-metered')
        if i==3:
            call('cut','later-trailer-slice',91)
            # A zeroed region is neither the saved original nor the intended
            # replacement here. It must still stop without touching any file.
            offset=int(next(l.split('=',1)[1] for l in state.read_text('latin-1').splitlines()
                            if l.startswith('boundary=')))
            check_held(archive,'cut',lambda b:b[:offset]+bytes(8)+b[offset+8:])
        if i==2:
            call('cut','before-truncate',91)
            intent=state.read_bytes()
            call('cut','post-cut-journal-unavailable',1)
            # A failure publishing NEXT leaves the old recovery record usable,
            # even though the trimmed archive already reached stable storage.
            assert state.read_bytes()==intent and b'phase=CUT_INTENT' in intent
        if i==1:
            call('cut','after-truncate-before-sync',91)
            # The shorter length is visible after process death; that does not
            # prove it was fsynced. A failed retry must retain the cut intent.
            intent=state.read_bytes()
            assert b'phase=CUT_INTENT' in intent
            residual=archive.read_bytes()
            call('cut','unavailable-source-sync',1)
            assert state.read_bytes()==intent and archive.read_bytes()==residual
        if i==0:call('cut','after-truncate',91)
        call('cut');verify(i)
        assert b'oldPatch=' not in state.read_bytes() and b'patch=' not in state.read_bytes()
    assert archive.stat().st_size==22
    call('publish',rc=1);call('cut',rc=1)
    print('PASS')
