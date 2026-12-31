#!/usr/bin/env python3
"""Generate CodeTern launcher, notification and document vectors from the source SVG."""
from pathlib import Path
import xml.etree.ElementTree as ET
from copy import deepcopy


ROOT = Path(__file__).resolve().parents[1]
BRAND = ROOT / "app/design/brand"
RES = ROOT / "app/src/main/res"
ANDROID = "http://schemas.android.com/apk/res/android"
SVG = "http://www.w3.org/2000/svg"
ET.register_namespace("android", ANDROID)
ET.register_namespace("", SVG)


def write_xml(path, element):
    path.parent.mkdir(parents=True, exist_ok=True)
    ET.indent(element, space="    ")
    ET.ElementTree(element).write(path, encoding="utf-8", xml_declaration=True)


def android_attributes(**values):
    return {f"{{{ANDROID}}}{name}": str(value) for name, value in values.items()}


def vector(paths, *, monochrome=False, notification=False):
    root = ET.Element("vector", android_attributes(
        width="24dp" if notification else "108dp",
        height="24dp" if notification else "108dp",
        viewportWidth="108", viewportHeight="108", autoMirrored="false",
    ))
    parent = root
    if notification:
        # Map the adaptive safe-zone artwork to ~20dp of a transparent 24dp canvas.
        parent = ET.SubElement(root, "group", android_attributes(
            pivotX="54", pivotY="54", scaleX="1.62", scaleY="1.62",
        ))
    for path in paths:
        attrs = {"pathData": path.attrib["d"]}
        fill = path.get("fill", "none")
        attrs["fillColor"] = "@android:color/transparent" if fill == "none" else ("#FFFFFF" if monochrome else fill)
        if "stroke" in path.attrib:
            attrs.update(
                strokeColor="#FFFFFF" if monochrome else path.attrib["stroke"],
                strokeWidth=path.attrib["stroke-width"],
                strokeLineCap=path.attrib["stroke-linecap"],
                strokeLineJoin=path.attrib["stroke-linejoin"],
            )
        ET.SubElement(parent, "path", android_attributes(**attrs))
    return root


def main():
    source = ET.parse(BRAND / "codetern-icon.svg").getroot()
    paths = {element.attrib["id"]: element for element in source.findall(f"{{{SVG}}}path")}
    background = paths["background"]
    mark = [path for name, path in paths.items() if name != "background"]
    # The wing is a color overlay, already contained in the silhouette.
    silhouette = [path for path in mark if path.get("id") != "wing"]
    write_xml(RES / "mipmap-anydpi/ic_launcher.xml", vector([background, *mark]))
    write_xml(RES / "drawable/ic_launcher_foreground.xml", vector(mark))
    write_xml(RES / "drawable/ic_launcher_monochrome.xml", vector(silhouette, monochrome=True))
    write_xml(RES / "drawable/ic_notification.xml", vector(silhouette, monochrome=True, notification=True))

    resources = ET.Element("resources")
    ET.SubElement(resources, "color", {"name": "codetern_icon_background"}).text = background.attrib["fill"]
    write_xml(RES / "values/brand.xml", resources)

    for qualifier, monochrome in [("mipmap-anydpi-v26", False), ("mipmap-anydpi-v33", True)]:
        adaptive = ET.Element("adaptive-icon")
        ET.SubElement(adaptive, "background", android_attributes(drawable="@color/codetern_icon_background"))
        ET.SubElement(adaptive, "foreground", android_attributes(drawable="@drawable/ic_launcher_foreground"))
        if monochrome:
            ET.SubElement(adaptive, "monochrome", android_attributes(drawable="@drawable/ic_launcher_monochrome"))
        write_xml(RES / qualifier / "ic_launcher.xml", adaptive)

    # The previews use the 72dp launcher viewport. Android applies its own mask.
    preview = deepcopy(source)
    preview.set("viewBox", "18 18 72 72")
    preview.set("id", "icon")
    for dimension in ("width", "height"):
        preview.attrib.pop(dimension, None)  # Fit each <use> viewport, including small launcher sizes.
    preview.tag = f"{{{SVG}}}symbol"
    for path in preview.findall(f"{{{SVG}}}path"):
        path.set("fill", "var(--" + path.get("id") + ", " + path.get("fill") + ")")
    html = BRAND / "preview.html"
    start, end = "<!-- brand-mark:start -->", "<!-- brand-mark:end -->"
    before, remaining = html.read_text(encoding="utf-8").split(start, 1)
    _, after = remaining.split(end, 1)
    markup = before + start + "\n" + ET.tostring(preview, encoding="unicode") + "\n" + end + after
    html.write_text(markup, encoding="utf-8")

    source.remove(background)
    source.set("viewBox", "24 24 60 60")
    source.set("width", "60")
    source.set("height", "60")
    for path in mark:
        if path.get("fill") == "#F1FFF9":
            path.set("fill", background.get("fill"))
        else:
            path.set("fill", "#00A988" if path.get("id") == "wing" else "#008A73")
    source.find(f"{{{SVG}}}desc").text = "Tern and terminal prompt on a transparent background."
    write_xml(BRAND / "codetern-mark.svg", source)
    print("Generated CodeTern adaptive, monochrome, notification and document icons.")


if __name__ == "__main__":
    main()
