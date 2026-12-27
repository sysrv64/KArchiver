"""Create the official 7-Zip compressed-index fixture for Molt's parser."""
import pathlib
import subprocess
import sys
import tempfile

exe, output = pathlib.Path(sys.argv[1]).resolve(), pathlib.Path(sys.argv[2]).resolve()
if output.exists():
    raise FileExistsError(output)
with tempfile.TemporaryDirectory() as temp:
    work = pathlib.Path(temp)
    names = []
    for i in range(40):
        name = f"row-{i:02d}-bounded-metadata.txt"
        (work / name).write_text(f"row={i}\n", encoding="utf-8")
        names.append(name)
    subprocess.run([str(exe), "a", "-t7z", "-mx=3", "-ms=off", "-mhc=on",
                    "-mmt=1", "-mtc=off", "-mtm=off", "-mta=off", str(output),
                    *names], cwd=work, check=True)
