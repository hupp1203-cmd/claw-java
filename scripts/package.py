"""Bundle the shaded jar and launchers. Run after mvn clean verify."""
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
version = ET.parse(root / "pom.xml").findtext("{*}version")
name = f"claw-java-{version}"
jar = root / "claw-cli/target" / f"claw-cli-{version}.jar"
target = root / "target" / f"{name}.zip"
target.parent.mkdir(exist_ok=True)
with ZipFile(target, "w", compression=ZIP_DEFLATED) as bundle:
    bundle.write(jar, f"{name}/{jar.name}")
    for entry in ("claw", "claw.cmd", "README.md", "STATUS.md", "PLAN.md", "scripts/echo_mcp.py"):
        bundle.write(root / entry, f"{name}/{entry}")
    for case in sorted((root / "evals/cases").glob("*.json")):
        bundle.write(case, f"{name}/evals/cases/{case.name}")
with ZipFile(target) as bundle:
    if bundle.testzip() is not None:
        raise RuntimeError("Invalid archive")
print(target)
