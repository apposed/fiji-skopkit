"""One SciJava command per simple op, all in ScikitOpsCommands.java.

    python3 gen_commands.py <ops-cache.json> <out ScikitOpsCommands.java>

Simple means what the script trial meant: one image in, one image or label
image out, every other parameter a number, boolean, string or choice. A
parameter whose default is None is left out, so the op keeps its default.
"""

import json
import os
import sys

JAVA_TYPES = {"int": "int", "float": "double", "bool": "boolean", "str": "String"}
KEYWORDS = {"abstract", "boolean", "char", "class", "default", "double", "float",
            "int", "long", "new", "package", "short", "static", "switch", "this"}


#: What an op's signature cannot say yet, by function name. Each entry is
#: better fixed in the op itself, and then dropped from here.
TOUCHES = {
    "microsam2": {
        # The op's MODELS, then its BASE_MODELS: it types model as a plain
        # str, so its spec has no choices to offer.
        "choices": {"model": [
            "hvit_t_cells", "hvit_s_cells", "hvit_b_cells", "hvit_l_cells",
            "hvit_s_em_mito", "hvit_s_em_nuclei",
            "hvit_t", "hvit_s", "hvit_b", "hvit_l",
        ]},
        # The decoder settings default to None, meaning micro_sam's tuned
        # values, which differ by model and by 2D or 3D. A field needs one
        # number, so these start at hvit_t_cells' 2D values (micro_sam's
        # DEFAULT_POSTPROCESSING) -- right for the default model on a 2D image.
        "defaults": {
            "foreground_threshold": 0.5, "density_threshold": 30.0, "min_size": 50,
            "foreground_weight": 0.9, "sigma": 0.5, "n_iter": 50, "dt": 1.0,
        },
        "notes": {
            "foreground_threshold": "decoder models",
            "density_threshold": "decoder models",
            "min_size": "decoder models",
            "foreground_weight": "decoder models",
            "sigma": "decoder models",
            "n_iter": "decoder models",
            "dt": "decoder models",
            "pred_iou_thresh": "base models",
            "stability_score_thresh": "base models",
            "min_object_size": "base models",
        },
    },
}


def label(name):
    return name.replace("_", " ").capitalize()


def camel(name):
    return "".join(part.capitalize() for part in name.replace(".", "_").split("_"))


def java_string(value):
    return '"%s"' % str(value).replace("\\", "\\\\").replace('"', '\\"')


def java_literal(kind, value):
    if kind == "bool":
        return "true" if value else "false"
    if kind == "float":
        return repr(float(value))
    if kind == "int":
        return str(int(value))
    return java_string(value)


def field(param, touches):
    """(field lines, how it goes into the args map), or None if not simple."""
    kind = param["type"]["name"]
    if "default" not in param:
        return None
    default = touches.get("defaults", {}).get(param["name"], param["default"])
    if default is None:
        return ([], None)
    name = param["name"] + ("_" if param["name"] in KEYWORDS else "")
    text = label(param["name"])
    note = touches.get("notes", {}).get(param["name"])
    if note:
        text += " (%s)" % note
    attrs = ["label = %s" % java_string(text)]
    choices = touches.get("choices", {}).get(param["name"])
    if choices:
        attrs.append("choices = {%s}" % ", ".join(java_string(c) for c in choices))
    if kind == "enum":
        choices = param["type"]["choices"]
        names = [c["name"] for c in choices]
        default = next((c["name"] for c in choices if c["value"] == param["default"]), names[0])
        attrs.append("choices = {%s}" % ", ".join(java_string(n) for n in names))
        decl = "private String %s = %s;" % (name, java_string(default))
        cases = " : ".join('%s.equals(%s) ? %s' % (java_string(c["name"]), name, java_string(c["value"]))
                           for c in choices)
        value = "(%s : %s)" % (cases, name)
    elif kind in JAVA_TYPES:
        ui = param.get("ui") or {}
        for key, attr in (("min", "min"), ("max", "max"), ("step", "stepSize")):
            if key in ui:
                attrs.append("%s = %s" % (attr, java_string(ui[key])))
        if ui.get("widget_type", "").endswith("Slider"):
            attrs.append("style = NumberWidget.SLIDER_STYLE")
        decl = "private %s %s = %s;" % (JAVA_TYPES[kind], name, java_literal(kind, default))
        value = name
    else:
        return None
    lines = ["\t\t@Parameter(%s)" % ", ".join(attrs), "\t\t" + decl]
    return (lines, 'args.put(%s, %s);' % (java_string(param["name"]), value))


def command(op):
    images = [p for p in op["params"] if p.get("role") == "image"]
    others = [p for p in op["params"] if p.get("role") != "image"]
    outputs = op["outputs"]
    if len(images) != 1 or any(p.get("role") for p in others):
        return None
    if len(outputs) != 1 or outputs[0].get("role") not in ("image", "labels"):
        return None
    module, function = op["name"].split(":")
    namespace = module[len("skop.ops."):].split(".")[0]
    touches = TOUCHES.get(function, {})
    fields, puts = [], []
    for p in others:
        made = field(p, touches)
        if made is None:
            return None
        lines, put = made
        fields += lines
        if put:
            puts.append(put)
    summary = (op.get("doc") or "").strip().splitlines()[0] if op.get("doc") else ""
    menu = "Plugins>scikit-ops>%s>%s" % (label(namespace), label(function))
    labels = outputs[0]["role"] == "labels"
    body = [
        "\t/** %s Runs {@code %s}. */" % (summary, op["name"]),
        "\t@Plugin(type = Command.class, menuPath = %s," % java_string(menu),
        "\t\tattrs = @Attr(name = SkopService.OP_ATTR, value = %s))" % java_string(op["name"]),
        "\tpublic static class %s implements Command {" % (camel(namespace) + camel(function)),
        "",
        "\t\t@Parameter",
        "\t\tprivate Skop skop;",
    ]
    if labels:
        body += ["", "\t\t@Parameter", "\t\tprivate DatasetService datasets;"]
    body += ["", "\t\t@Parameter(label = \"Image\")", "\t\tprivate Dataset image;", ""]
    body += fields
    if labels:
        body += ["\t\t@Parameter(label = \"Output\", choices = { LabelOutputs.BOTH, "
                 "LabelOutputs.ROI_MANAGER, LabelOutputs.LABEL_IMAGE })",
                 "\t\tprivate String output = LabelOutputs.BOTH;",
                 "\t\t@Parameter(label = \"Make copy\", description = \"Run on a copy of the "
                 "image, titled with the op, so earlier results keep their own windows\")",
                 "\t\tprivate boolean make_copy = false;"]
    body += ["", "\t\t@Parameter(type = ItemIO.OUTPUT)", "\t\tprivate Dataset result;", "",
             "\t\t@Override", "\t\tpublic void run() {",
             "\t\t\tMap<String, Object> args = new HashMap<>();"]
    body += ["\t\t\t" + put for put in puts]
    call = 'skop.run(%s, image, args)' % java_string("%s.%s" % (namespace, function))
    if labels:
        body.append("\t\t\tresult = LabelOutputs.deliver(%s, output, make_copy, %s, datasets, image);"
                    % (call, java_string(function)))
    else:
        body.append("\t\t\tresult = (Dataset) %s;" % call)
    body += ["\t\t}", "\t}", ""]
    return "\n".join(body)


HEADER = open(os.path.join(os.path.dirname(__file__), "license_header.txt")).read() + """\
package org.apposed.skop.fiji;

import java.util.HashMap;
import java.util.Map;

import net.imagej.Dataset;
import net.imagej.DatasetService;

import org.scijava.ItemIO;
import org.scijava.command.Command;
import org.scijava.plugin.Attr;
import org.scijava.plugin.Parameter;
import org.scijava.plugin.Plugin;
import org.scijava.widget.NumberWidget;

/**
 * scikit-ops' ops as ordinary Fiji commands, one per op. Generated by
 * gen_commands.py from scikit-ops' op list; edit freely.
 * <p>
 * Fiji's menu bar lists only commands it knows when it starts, and the ops
 * registered at runtime are not among them. These are: each is a plain
 * {@code @Plugin} command, found through the jar's plugin index, that hands
 * its parameters to {@link Skop#run(String, Object, Map)}. Each names its op
 * in a {@link SkopService#OP_ATTR} attribute, so the op's generic module is
 * kept out of search rather than listed twice.
 */
public final class ScikitOpsCommands {

\tprivate ScikitOpsCommands() {
\t\t// Prevent instantiation of utility class.
\t}

"""


def main():
    cache, out = sys.argv[1], sys.argv[2]
    ops = json.load(open(cache))["ops"]
    parts, skipped = [], []
    for op in ops:
        if ".workflows." in op["module"]:
            continue
        made = command(op)
        if made is None:
            skipped.append(op["name"].split(":")[1])
        else:
            parts.append(made)
    with open(out, "w") as f:
        f.write(HEADER + "\n".join(parts).rstrip("\n") + "\n}\n")
    print(len(parts), "commands written;", len(skipped), "ops skipped:", ", ".join(skipped))


if __name__ == "__main__":
    main()
