/*-
 * #%L
 * scikit-ops in Fiji: every op, as its own SciJava command.
 * %%
 * Copyright (C) 2026 scikit-ops developers.
 * %%
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */
package org.apposed.skop.fiji;

import ij.ImagePlus;
import ij.WindowManager;
import ij.gui.Roi;
import ij.plugin.filter.ThresholdToSelection;
import ij.plugin.frame.RoiManager;
import ij.process.ByteProcessor;
import ij.process.ImageProcessor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.imagej.Dataset;
import net.imagej.DatasetService;
import net.imagej.ImgPlus;
import net.imglib2.Cursor;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.img.ImgView;
import net.imglib2.roi.labeling.ImgLabeling;
import net.imglib2.roi.labeling.LabelRegion;
import net.imglib2.roi.labeling.LabelRegions;

/**
 * Where a command's label image goes: the ROI Manager, a label image, or both,
 * the choice StarDist's Fiji plugin offers.
 * <p>
 * The ROI Manager is ImageJ 1.x's, and nothing in ImageJ2 adds a module's ROIs
 * to it, so this is the one class here that uses ImageJ 1.x directly.
 */
public final class LabelOutputs {

	/** What a command offers, in this order; the first is the default. */
	public static final String BOTH = "Both";
	public static final String ROI_MANAGER = "ROI Manager";
	public static final String LABEL_IMAGE = "Label image";

	private LabelOutputs() {
		// Prevent instantiation of utility class.
	}

	/**
	 * Sends a labeling where {@code output} says.
	 *
	 * @return the label image, or null when only the ROI Manager was asked for.
	 */
	public static Dataset deliver(Object labeling, String output,
		DatasetService datasets, Dataset image)
	{
		return deliver(labeling, output, false, null, datasets, image);
	}

	/**
	 * Sends a labeling where {@code output} says, onto a copy of the image when
	 * {@code copy} is set -- what Ctrl-Shift-D before the op does by hand.
	 * <p>
	 * The copy is titled after the op, e.g. {@code cells - microsam2}, and the
	 * outlines are shown on it the way they always are, through the ROI
	 * Manager's Show All. That draws them on the window, so each copy keeps its
	 * own when the next run refills the manager.
	 *
	 * @param op the op's name, for the titles; used only with {@code copy}.
	 * @return the label image, or null when only the ROI Manager was asked for.
	 */
	public static Dataset deliver(Object labeling, String output, boolean copy,
		String op, DatasetService datasets, Dataset image)
	{
		ImgLabeling<?, ?> labels = (ImgLabeling<?, ?>) labeling;
		String title = image.getName().replaceFirst("\\.[A-Za-z0-9]{1,5}$", "") +
			" - " + op;
		if (!LABEL_IMAGE.equals(output)) {
			// Note: the image the command ran on is the current one, as the
			// ROI Manager has always assumed.
			ImagePlus target = WindowManager.getCurrentImage();
			if (copy && target != null) {
				target = target.duplicate();
				target.setTitle(WindowManager.makeUniqueName(title));
				target.show();
			}
			toRoiManager(labels, target);
		}
		if (ROI_MANAGER.equals(output)) return null;
		return copy ? toDataset(labels, datasets, title + " labels") :
			toDataset(labels, datasets, image);
	}

	/** A label image, as a Dataset of its labels, so that Fiji shows it. */
	public static Dataset toDataset(ImgLabeling<?, ?> labeling,
		DatasetService datasets, Dataset image)
	{
		return toDataset(labeling, datasets, "Labels of " + image.getName());
	}

	@SuppressWarnings({ "rawtypes", "unchecked" })
	private static Dataset toDataset(ImgLabeling<?, ?> labeling,
		DatasetService datasets, String name)
	{
		RandomAccessibleInterval index = labeling.getIndexImg();
		return datasets.create(new ImgPlus(ImgView.wrap(index), name));
	}

	/**
	 * One outline per label in the ROI Manager, replacing what was there; in a
	 * stack, one per label per slice it reaches, set to that slice.
	 */
	public static void toRoiManager(ImgLabeling<?, ?> labeling) {
		toRoiManager(labeling, WindowManager.getCurrentImage());
	}

	/** As {@link #toRoiManager(ImgLabeling)}, shown on {@code shown}. */
	private static void toRoiManager(ImgLabeling<?, ?> labeling, ImagePlus shown) {
		RoiManager manager = RoiManager.getRoiManager();
		manager.reset();
		for (Roi roi : outlines(labeling)) manager.addRoi(roi);
		if (shown != null) manager.runCommand(shown, "Show All");
	}

	/**
	 * One outline per label, in label order; in a stack, one per label per
	 * slice it reaches, set to that slice.
	 */
	private static List<Roi> outlines(ImgLabeling<?, ?> labeling) {
		LabelRegions<?> regions = new LabelRegions<>(labeling);
		List<Object> names = new ArrayList<>(regions.getExistingLabels());
		names.sort((a, b) -> compareLabels(a.toString(), b.toString()));
		boolean stack = labeling.numDimensions() > 2;

		List<Roi> rois = new ArrayList<>();
		for (Object name : names) {
			@SuppressWarnings({ "rawtypes", "unchecked" })
			LabelRegion<?> region = ((LabelRegions) regions).getLabelRegion(name);
			int x0 = (int) region.min(0), y0 = (int) region.min(1);
			int width = (int) region.dimension(0), height = (int) region.dimension(1);
			Map<Long, ByteProcessor> planes = new TreeMap<>();
			Cursor<?> cursor = region.inside().cursor();
			while (cursor.hasNext()) {
				cursor.fwd();
				long z = stack ? cursor.getLongPosition(2) : 0;
				planes.computeIfAbsent(z, k -> new ByteProcessor(width, height))
					.set((int) cursor.getLongPosition(0) - x0,
						(int) cursor.getLongPosition(1) - y0, 255);
			}
			for (Map.Entry<Long, ByteProcessor> plane : planes.entrySet()) {
				ByteProcessor mask = plane.getValue();
				mask.setThreshold(255, 255, ImageProcessor.NO_LUT_UPDATE);
				Roi roi = ThresholdToSelection.run(new ImagePlus("", mask));
				if (roi == null) continue;
				roi.setLocation(x0 + roi.getBounds().x, y0 + roi.getBounds().y);
				roi.setName(name.toString());
				if (stack) roi.setPosition((int) (plane.getKey() + 1));
				rois.add(roi);
			}
		}
		return rois;
	}

	/** Numeric labels in numeric order, "2" before "10"; others by name. */
	private static int compareLabels(String a, String b) {
		try {
			return Long.compare(Long.parseLong(a), Long.parseLong(b));
		}
		catch (NumberFormatException exc) {
			return a.compareTo(b);
		}
	}
}
