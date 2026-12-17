#@script (language="appose-python")
# /// script
# requires-python = ">=3.12,<3.13"
# dependencies = ["vispy", "pyqt6", "pyopengl", "appose>=0.12.0,<0.13"]
# ///
#@ Img image
#@ Double (label="Z stretch", description="Voxel depth over pixel width", value=1.0) z_scale

# Volume-renders a multichannel z-stack with vispy: each channel is its own
# volume, and the volumes add up, so red and green overlap as yellow.
# Try it on File > Open Samples > Confocal Series. Drag to rotate.
#
# The image arrives as a plain numpy array, without its axis names, in
# ImageJ's x, y, c, z, t order reversed: (z, c, y, x) for a single-timepoint
# stack once the length-1 time axis is gone.

import numpy as np
from vispy import app, scene
from vispy.color import Colormap
from vispy.visuals.transforms import STTransform

COLORS = ["red", "green", "blue", "magenta", "cyan", "yellow"]

data = image.squeeze()
if data.ndim == 3:
    data = data[:, np.newaxis]  # one channel
if data.ndim != 4:
    raise ValueError(f"Expected a (z, c, y, x) stack, got shape {image.shape}")

app.use_app("pyqt6")
canvas = scene.SceneCanvas(title="vispy volume", keys="interactive", size=(800, 800))
view = canvas.central_widget.add_view()

for c in range(data.shape[1]):
    channel = data[:, c].astype(np.float32)
    lo, hi = np.percentile(channel, (1, 99.9))
    volume = scene.visuals.Volume(
        channel,
        parent=view.scene,
        method="mip",
        clim=(lo, hi),
        cmap=Colormap(["black", COLORS[c % len(COLORS)]]),
    )
    volume.set_gl_state("additive")
    volume.transform = STTransform(scale=(1, 1, z_scale))

view.camera = scene.TurntableCamera(fov=40)
view.camera.set_range()
canvas.show()
# Assigned, so its exit code isn't shown as the script's result
exit_code = app.run()
