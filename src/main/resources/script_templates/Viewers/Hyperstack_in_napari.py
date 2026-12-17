#@script (language="appose-python")
# /// script
# requires-python = ">=3.12,<3.13"
# dependencies = ["napari[pyqt6]", "appose>=0.12.0,<0.13"]
# ///
#@ Img image

# Shows an ImageJ hyperstack in napari, one layer per channel, with sliders
# for z and time. Try it on File > Open Samples > Mitosis (5D stack).
#
# The image arrives as a plain numpy array, without its axis names, in
# ImageJ's x, y, c, z, t order reversed: (t, z, c, y, x), less any axis
# of length 1.

import napari
from qtpy.QtWidgets import QApplication

data = image.squeeze()
if data.ndim == 5:
    channel_axis, labels = 2, ("t", "z", "y", "x")
elif data.ndim == 4:
    channel_axis, labels = 1, ("z", "y", "x")
else:
    channel_axis, labels = None, ("z", "y", "x")[-data.ndim:]

viewer = napari.Viewer()
viewer.add_image(data, channel_axis=channel_axis)
viewer.dims.axis_labels = labels
# napari.run() only works on the main thread (it sets up Ctrl+C handling),
# and Appose runs this script on a worker thread, so start Qt's loop directly.
# Assigned, so its exit code isn't shown as the script's result
exit_code = QApplication.instance().exec()
