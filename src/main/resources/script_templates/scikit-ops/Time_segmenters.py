# Time several segmenters on the open image.
#
# Each method runs once to warm up -- that first run builds its environment and
# loads its model -- and then RUNS more times, timed. The "Segmenter timings"
# table gives each method's warm-up time, and its average, fastest and slowest
# time over the timed runs, with how many objects it found.
#
# The times are what a Fiji user waits for: the image going to the method, the
# segmentation, and the labels coming back.
#
# The methods and their settings are the ones in "Try all segmenters". Change
# them here, or put a # in front of a line to skip a method, then press Run.

#@ ImagePlus imp

from ij import IJ
from ij.measure import ResultsTable
from java.lang import System, Throwable
from net.imglib2.roi.labeling import LabelRegions
from fiji_skopkit import skop

# ---- What to time -----------------------------------------------------------

METHODS = [
    ("cellpose3", skop.segment.cellpose3,       dict(model="cyto3", diameter=30)),
    ("cellpose4", skop.segment.cellpose4,       dict(diameter=0)),
    ("stardist",  skop.segment.stardist2d_he,   dict(prob_thresh=0.5, nms_thresh=0.4)),
    ("microsam",  skop.segment.microsam,        dict(model="vit_b_lm", tile=True, tile_size=1024, halo=64)),
    ("microsam2", skop.segment.microsam2,       dict(model="hvit_t_cells", tile_size=1024, halo=128,
                                                     global_normalization=True)),
]

RUNS = 5

# ---- Nothing to change below ------------------------------------------------


def timed(op, settings):
    """Runs an op once on the image: (seconds it took, its labels)."""
    start = System.currentTimeMillis()
    labels = op(imp, **settings)
    return (System.currentTimeMillis() - start) / 1000.0, labels


table = ResultsTable()
for name, op, settings in METHODS:
    times = []
    count = 0
    error = ""
    try:
        IJ.log("Timing %s: warm-up" % name)
        warmup, labels = timed(op, settings)
        for run in range(RUNS):
            IJ.log("Timing %s: run %d of %d" % (name, run + 1, RUNS))
            seconds, labels = timed(op, settings)
            times.append(seconds)
        count = len(LabelRegions(labels).getExistingLabels())
    except (Exception, Throwable) as problem:
        error = str(problem)
        IJ.log("Timing %s failed: %s" % (name, error))

    table.addRow()
    table.addValue("Method", name)
    table.addValue("Objects", count)
    if times:
        table.addValue("Warm-up (s)", warmup)
        table.addValue("Average (s)", sum(times) / len(times))
        table.addValue("Fastest (s)", min(times))
        table.addValue("Slowest (s)", max(times))
    table.addValue("Error", error)

table.show("Segmenter timings")
IJ.log("Timing: done")
