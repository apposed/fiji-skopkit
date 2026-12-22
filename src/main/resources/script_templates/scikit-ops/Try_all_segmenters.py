# Try several segmenters on the open image, and compare them side by side.
#
# Each method below runs on the image, and the results come back as one
# stack: slice 1 is the image itself, and every slice after it is the image
# with one method's outlines drawn in. Scroll through the slices to compare.
# Each slice's label says the method, how many objects it found and how long
# it took; the "Try all" table has the same numbers.
#
# The settings are here, in the script, not in a dialog. Change a number, or
# put a # in front of a line to skip that method, then press Run.
#
# The first run of each method is slow: it may build its environment and
# download its model. Run the script a second time for fair timings.

#@ ImagePlus imp

from ij import IJ, ImagePlus, ImageStack
from ij.measure import ResultsTable
from ij.plugin.filter import RankFilters
from ij.process import Blitter
from java.awt import Color
from java.lang import System, Throwable
from net.imglib2.img.display.imagej import ImageJFunctions
from net.imglib2.roi.labeling import LabelRegions
from fiji_skopkit import skop

# ---- What to try ------------------------------------------------------------
# name, op, settings. The settings are the op's own: Plugins > scikit-ops lists
# every one, with its defaults, in each op's dialog. The micro-sam lines tile
# at 1024 px, which suits big photos; for small images, tiles do not matter.

METHODS = [
    ("cellpose3", skop.segment.cellpose3,       dict(model="cyto3", diameter=30)),
    ("cellpose4", skop.segment.cellpose4,       dict(diameter=0)),
    ("stardist",  skop.segment.stardist2d_he,   dict(prob_thresh=0.5, nms_thresh=0.4)),
    ("microsam",  skop.segment.microsam,        dict(model="vit_b_lm", tile=True, tile_size=1024, halo=64)),
    ("microsam2", skop.segment.microsam2,       dict(model="hvit_t_cells", tile_size=1024, halo=128,
                                                     global_normalization=True)),
]

OUTLINE_COLOR = Color.YELLOW

# ---- Nothing to change below ------------------------------------------------


def outlined(image, labels):
    """A copy of the image (as RGB) with every object's border drawn in."""
    index = ImageJFunctions.wrapFloat(labels.getIndexImg(), "labels").duplicate().getProcessor()
    # A border is where the label changes within a pixel's neighbourhood:
    # there, the largest label nearby differs from the smallest.
    high = index.duplicate()
    RankFilters().rank(high, 1, RankFilters.MAX)
    low = index.duplicate()
    RankFilters().rank(low, 1, RankFilters.MIN)
    high.copyBits(low, 0, 0, Blitter.SUBTRACT)
    border = high.convertToByteProcessor(False)
    border.threshold(0)  # 255 on a border, 0 elsewhere

    result = image.duplicate()
    result.setColor(OUTLINE_COLOR)
    result.setRoi(0, 0, result.getWidth(), result.getHeight())
    result.fill(border)
    return result


if imp.getStackSize() > 1:
    IJ.error("Try all segmenters", "This script works on a single 2D image; this one has %d slices."
             % imp.getStackSize())
else:
    image = imp.getProcessor().convertToColorProcessor()
    stack = ImageStack(imp.getWidth(), imp.getHeight())
    stack.addSlice("image", image.duplicate())
    table = ResultsTable()

    for name, op, settings in METHODS:
        IJ.log("Try all: running %s ..." % name)
        start = System.currentTimeMillis()
        try:
            labels = op(imp, **settings)
            seconds = (System.currentTimeMillis() - start) / 1000.0
            count = len(LabelRegions(labels).getExistingLabels())
            stack.addSlice("%s - %d objects - %.1f s" % (name, count, seconds), outlined(image, labels))
            error = ""
        except (Exception, Throwable) as problem:
            seconds = (System.currentTimeMillis() - start) / 1000.0
            count = 0
            error = str(problem)
            stack.addSlice("%s - failed" % name, image.duplicate())
            IJ.log("Try all: %s failed: %s" % (name, error))
        table.addRow()
        table.addValue("Method", name)
        table.addValue("Objects", count)
        table.addValue("Seconds", seconds)
        table.addValue("Error", error)

    ImagePlus("Try all - " + imp.getTitle(), stack).show()
    table.show("Try all")
    IJ.log("Try all: done")
