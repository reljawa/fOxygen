"""Two inert test ZIPs. Only the banner bytes change, including across reinstalls."""
from pathlib import Path
import zipfile

assets = Path(__file__).resolve().parents[1] / "docs/assets"
metadata = """id=foxygen.banner.sample
name=fOxygen Banner Sample
author=RelJawa
version=v1
versionCode=1
axeronPlugin=30000
banner=banner.png
description=Local banner refresh test
"""
for label, image in (("A", "logo.png"), ("B", "social-preview.png")):
    with zipfile.ZipFile(f"Banner-{label}.zip", "w") as archive:
        archive.writestr(zipfile.ZipInfo("module.prop"), metadata.encode())
        archive.writestr(zipfile.ZipInfo("banner.png"), (assets / image).read_bytes())
