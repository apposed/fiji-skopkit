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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.apposed.appose.util.Json;
import org.apposed.skop.fiji.wire.Description;
import org.apposed.skop.fiji.wire.OpSpec;
import org.apposed.skop.fiji.wire.ParamSpec;
import org.apposed.skop.fiji.wire.Wire;
import org.scijava.app.StatusService;
import org.scijava.command.Command;
import org.scijava.log.LogService;
import org.scijava.module.ModuleService;
import org.scijava.plugin.Parameter;
import org.scijava.plugin.Plugin;
import org.scijava.plugin.PluginInfo;
import org.scijava.plugin.PluginService;
import org.scijava.service.AbstractService;
import org.scijava.service.SciJavaService;
import org.scijava.service.Service;

/**
 * Finds the ops, registers one command per op, and owns the runner.
 * <p>
 * <strong>Registration must not block startup.</strong> Describing the ops
 * imports every module under {@code skop.ops}, and on a first launch it must
 * build the {@code minimal} environment before it can do even that -- which is
 * a download. So registration happens on a background thread, and the answer
 * is cached on disk keyed by a hash of the ops tree, so that the second launch
 * populates the menu immediately and only re-describes when the ops have
 * actually changed.
 * <p>
 * A user who has already paid for an environment build in napari does not pay
 * again here: environments land in Appose's shared directory, not anywhere
 * under the Fiji installation, so the two front ends share them.
 *
 * @author Curtis Rueden
 */
@Plugin(type = Service.class)
public class SkopService extends AbstractService implements SciJavaService {

	/**
	 * The attribute a command sets to the full name of the op it wraps, as
	 * {@link ScikitOpsCommands}' do. That op's generic module is then hidden
	 * from search, so the op is listed once; it stays registered, for
	 * {@link Skop#run} and scripts.
	 */
	public static final String OP_ATTR = "skop.op";

	@Parameter
	private ModuleService modules;

	@Parameter(required = false)
	private PluginService plugins;

	@Parameter
	private LogService log;

	@Parameter(required = false)
	private StatusService status;

	@Parameter(required = false)
	private org.scijava.task.TaskService tasks;

	private SkopRunner runner;
	private Description description;
	private final List<OpModuleInfo> registered = new ArrayList<>();
	private CompletableFuture<Description> pending;

	// -- Initializable methods --

	@Override
	public void initialize() {
		// A Context instantiates every service it finds, so this runs at Fiji
		// startup -- which is exactly why it must not do any work here. It
		// starts discovery and returns; the menu fills in when it finishes.
		if (Boolean.getBoolean("skop.noAutoDiscover")) return;
		if (!available()) {
			log.debug("scikit-ops: no checkout and no carried recipes; no ops registered.");
			return;
		}
		discover();
	}

	// -- SkopService methods --

	/**
	 * The runner every op goes through.
	 *
	 * A checkout, when one is named ({@code SKOP_CHECKOUT}, or
	 * {@code -Dskop.checkout}): its code runs, edits and all. Otherwise the
	 * environment recipes this plugin carries, whose pinned scikit-ops runs.
	 *
	 * @return the runner.
	 * @throws IllegalStateException if there is no checkout and the carried
	 *           recipes cannot be unpacked.
	 */
	public synchronized SkopRunner runner() {
		if (runner == null) {
			runner = SkopRunner.fromCheckout();
			if (runner != null) {
				log.info("scikit-ops: running the checkout at " +
					runner.opsRoot().getParentFile());
			}
			else {
				try {
					runner = SkopRunner.bundled();
				}
				catch (IOException exc) {
					throw new IllegalStateException("No scikit-ops checkout, and the " +
						"environment recipes this plugin carries could not be unpacked",
						exc);
				}
				log.info("scikit-ops: running the version its environments pin; " +
					"recipes in " + runner.envsDir());
			}
			runner.subscribeBuild(new BuildTasks());
			runner.subscribeWorkers((op, env) -> log.info("scikit-ops: " +
				shortName(op) + " runs in the " + env + " environment; starting " +
				"its worker. It stays running for this Fiji session, so later runs " +
				"start faster."));
			runner.subscribeBuildProgress(this::reportBuild);
			runner.subscribeBuildError(chunk -> log.debug(chunk.trim()));
		}
		return runner;
	}

	/** The task service every run and every build reports through, or null. */
	public org.scijava.task.TaskService tasks() {
		return tasks;
	}

	/**
	 * Whether there is anything to run: a checkout, or the recipes this
	 * plugin carries.
	 */
	public synchronized boolean available() {
		if (runner != null || SkopRunner.fromCheckout() != null) return true;
		try {
			return !BundledEnvs.ids().isEmpty();
		}
		catch (IOException exc) {
			return false;
		}
	}

	/** The ops found so far, or an empty list if discovery has not finished. */
	public synchronized List<OpSpec> ops() {
		return description == null ? Collections.emptyList() : description.ops();
	}

	/** The modules registered for those ops. */
	public synchronized List<OpModuleInfo> registeredModules() {
		return Collections.unmodifiableList(new ArrayList<>(registered));
	}

	/**
	 * Describes the ops and registers a command for each, off this thread.
	 * <p>
	 * Idempotent while it is running: a second call returns the first call's
	 * future rather than starting a second discovery.
	 *
	 * @return a future completing with what was found.
	 */
	public synchronized CompletableFuture<Description> discover() {
		if (pending != null) return pending;
		if (description != null) return CompletableFuture.completedFuture(description);
		// Note: registration happens *inside* the supplied job, not in a
		// whenComplete on it. whenComplete returns a new stage, so a caller
		// waiting on this one could be handed the ops a moment before they
		// were registered -- and find an empty menu, intermittently.
		pending = CompletableFuture.supplyAsync(() -> {
			Description found;
			try {
				found = describe();
			}
			catch (Exception exc) {
				throw new IllegalStateException("Could not describe skop's ops", exc);
			}
			register(found);
			return found;
		});
		pending.whenComplete((found, error) -> {
			synchronized (SkopService.this) {
				pending = null;
			}
			if (error != null) {
				// Note: says what happened, and does not guess why. The
				// previous wording here claimed scikit-ops was unavailable,
				// which sent at least one person looking at their Python
				// environment when the environment was fine and the fault was
				// on this side of the wire.
				log.error("Could not register scikit-ops' ops.", error);
			}
		});
		return pending;
	}

	/**
	 * Describes the ops and registers them again, on this thread.
	 * <p>
	 * What {@link #discover()} does in the background, and unlike it, this
	 * always re-describes -- so it is also how a developer who has just edited
	 * an op picks up the change without restarting.
	 *
	 * @return what was found.
	 */
	public synchronized Description discoverNow() throws Exception {
		Description found = describe();
		register(found);
		return found;
	}

	/** Forgets every registered op, and the cached description with it. */
	public synchronized void unregister() {
		if (!registered.isEmpty()) {
			modules.removeModules(new ArrayList<>(registered));
			registered.clear();
		}
		description = null;
	}

	// -- Disposable methods --

	@Override
	public synchronized void dispose() {
		unregister();
		if (runner != null) {
			runner.close();
			runner = null;
		}
	}

	// -- Helper methods --

	/** The ops a command already wraps, by full name; see {@link #OP_ATTR}. */
	private Set<String> wrappedOps() {
		Set<String> ops = new HashSet<>();
		if (plugins == null) return ops;
		for (PluginInfo<Command> info : plugins.getPluginsOfType(Command.class)) {
			String op = info.get(OP_ATTR);
			if (op != null) ops.add(op);
		}
		return ops;
	}

	private Description describe() throws Exception {
		File cache = cacheFile();
		Description cached = readCache(cache);
		if (cached != null) {
			log.debug("Read " + cached.ops().size() + " op(s) from " + cache);
			return cached;
		}
		Description found = runner().describe();
		writeCache(cache, found);
		return found;
	}

	private synchronized void register(Description found) {
		unregister();
		description = found;

		List<OpModuleInfo> infos = new ArrayList<>(found.ops().size());
		List<String> workflows = new ArrayList<>();
		Set<String> wrapped = wrappedOps();
		for (OpSpec op : found.ops()) {
			if (op.isWorkflow()) {
				// A workflow's body calls skop.run on the ops a caller chose,
				// so it needs a Python runner ambient around it. This front end
				// deliberately has none: it drives the workers itself. Until
				// that is settled, a workflow is listed nowhere rather than
				// listed and broken.
				workflows.add(op.name());
				continue;
			}
			try {
				OpModuleInfo info = new OpModuleInfo(getContext(), op);
				if (wrapped.contains(op.name())) info.setVisible(false);
				infos.add(info);
			}
			catch (Exception exc) {
				// One malformed op must not cost the other sixty-two their
				// menu entries -- the same rule discovery itself follows.
				log.error("Could not register op " + op.name(), exc);
			}
		}
		modules.addModules(infos);
		registered.addAll(infos);

		log.info("scikit-ops: registered " + infos.size() + " op(s)");
		for (Description.LoadFailure failure : found.failures()) {
			log.warn(failure.message());
		}
		for (Description.ReadFailure failure : found.unreadable()) {
			// This side is behind skop, which is worth saying loudly, and is
			// not worth costing anyone the other ops.
			log.error("scikit-ops: " + failure);
		}
		if (!workflows.isEmpty()) {
			log.info("scikit-ops: " + workflows.size() + " workflow op(s) not " +
				"registered, because running one needs a Python runner this " +
				"front end does not have: " + String.join(", ", workflows));
		}
		for (OpModuleInfo info : infos) {
			for (ParamSpec param : info.unrenderableParams()) {
				log.debug(info.op().name() + ": no widget for '" + param.name() +
					"' (" + param.type() + "); it runs at its default.");
			}
		}
	}

	private void reportBuild(String title, long current, long maximum) {
		// A first run of a TensorFlow or PyTorch environment is minutes long,
		// and unlike a napari user launched from a terminal, a Fiji user has
		// nowhere else to look. Once per phase: progress within one arrives
		// many times a second.
		if (!title.equals(lastBuildTitle)) {
			lastBuildTitle = title;
			say("scikit-ops:   " + title);
		}
		org.scijava.task.Task task = building.get();
		if (task != null) {
			task.setStatusMessage(title);
			task.setProgressValue(current);
			task.setProgressMaximum(maximum);
		}
		if (status != null) {
			status.showStatus((int) current, (int) maximum,
				"Building scikit-ops environment: " + title);
		}
	}

	/**
	 * A SciJava task per environment build, so that a user can see one
	 * happening and how far along it is.
	 * <p>
	 * A build is the one thing here that can take minutes -- a TensorFlow or
	 * PyTorch stack is a multi-gigabyte download -- and it happens inside an
	 * op run, with nothing else to show for it. It is also nested inside that
	 * run's own task, which is why it gets a task of its own rather than
	 * borrowing one: "Running Otsu" stuck at 0% for four minutes says the
	 * wrong thing about what is going on.
	 * <p>
	 * Note that this is a single slot rather than a map. Appose's progress
	 * callbacks say nothing about which environment they belong to, so
	 * attributing them to anything other than the build currently in flight
	 * would be a guess -- and builds are serialized by
	 * {@code SkopRunner.environment} anyway.
	 */
	private final java.util.concurrent.atomic.AtomicReference<
		org.scijava.task.Task> building =
			new java.util.concurrent.atomic.AtomicReference<>();

	/** An op's short name, as scripts and the panel know it: segment.cellpose4. */
	private static String shortName(String opName) {
		int colon = opName.indexOf(':');
		if (colon < 0) return opName;
		String name = OpCollection.scriptName(opName.substring(0, colon),
			opName.substring(colon + 1));
		return name == null ? opName : name;
	}

	/** How the Log names each environment being prepared: whose it is. */
	private final Map<String, String> envLabels =
		new java.util.concurrent.ConcurrentHashMap<>();

	private String envLabel(String envId) {
		return envLabels.getOrDefault(envId, OpCollection.envLabel(null, envId));
	}

	/** When each environment's preparation began, for saying how long it took. */
	private final Map<String, Long> buildStarts =
		new java.util.concurrent.ConcurrentHashMap<>();

	/** The build phase last logged, so each is logged once. */
	private volatile String lastBuildTitle;

	/**
	 * Says something where a Fiji user looks while a build runs: the Log
	 * window, as well as the log, which Fiji shows only in its Console.
	 * <p>
	 * ImageJ 1.x is reached by reflection, so this jar does not depend on it;
	 * without it (headless, or a plain SciJava application) the log alone is
	 * used.
	 */
	private void say(String message) {
		log.info(message);
		// Note: only once imagej-legacy is up. Discovery runs on a background
		// thread from initialize(), so this can be reached while Fiji is still
		// starting; loading ij.IJ before imagej-legacy has patched it makes the
		// patching fail ("No _hooks field found in ij.IJ"), the LegacyService
		// with it, and Fiji exits at startup.
		if (!legacyReady()) return;
		try {
			Class.forName("ij.IJ").getMethod("log", String.class)
				.invoke(null, message);
		}
		catch (ReflectiveOperationException | LinkageError e) {
			// No ImageJ 1.x; the log will do.
		}
	}

	/**
	 * Whether imagej-legacy's service exists yet, and so has patched ImageJ
	 * 1.x. Checked by class name, which loads nothing.
	 */
	private boolean legacyReady() {
		for (Service service : getContext().getServiceIndex().getAll()) {
			if (service.getClass().getName().equals(
				"net.imagej.legacy.LegacyService")) return true;
		}
		return false;
	}

	/**
	 * Every half minute of a build, a line saying it is still going. pixi can
	 * download for minutes without starting a new phase, and silence for that
	 * long looks like a hang.
	 */
	private final java.util.concurrent.ScheduledExecutorService heartbeat =
		java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
			Thread thread = new Thread(r, "scikit-ops build heartbeat");
			thread.setDaemon(true);
			return thread;
		});

	/** The heartbeat of the build in flight; builds are serialized. */
	private volatile java.util.concurrent.ScheduledFuture<?> beat;

	/** 45 s, or 3 min 10 s. */
	private static String elapsed(long seconds) {
		if (seconds < 60) return seconds + " s";
		return seconds / 60 + " min " + seconds % 60 + " s";
	}

	private class BuildTasks implements SkopRunner.BuildListener {

		@Override
		public void started(String envId) {
			started(null, envId);
		}

		@Override
		public void started(OpCollection collection, String envId) {
			// Said for every first use in a session, because only pixi knows
			// whether this is a quick check or a download of gigabytes -- and
			// "ready in 2 s" versus "ready in 140 s" afterwards says which.
			buildStarts.put(envId, System.currentTimeMillis());
			envLabels.put(envId, OpCollection.envLabel(collection, envId));
			lastBuildTitle = null;
			if (runner.isBuilt(collection, envId)) {
				say("scikit-ops: using " + envLabel(envId) + ", " +
					"built earlier");
			}
			else {
				say("scikit-ops: building " + envLabel(envId) + ". This " +
					"happens once, downloads packages, and can take several minutes.");
				long start = buildStarts.get(envId);
				beat = heartbeat.scheduleAtFixedRate(() -> {
					long seconds = (System.currentTimeMillis() - start) / 1000;
					String phase = lastBuildTitle == null ? "" : " (" + lastBuildTitle + ")";
					say("scikit-ops:   still building " + envLabel(envId) + ", " +
						elapsed(seconds) + " so far" + phase);
					if (status != null) {
						status.showStatus("Building " + envLabel(envId) +
							", " + elapsed(seconds));
					}
				}, 30, 30, java.util.concurrent.TimeUnit.SECONDS);
			}
			if (tasks == null) return;
			org.scijava.task.Task task =
				tasks.createTask("Building " + envLabel(envId));
			task.setStatusMessage("Checking " + envId);
			task.start();
			building.set(task);
		}

		@Override
		public void finished(String envId, Exception error) {
			java.util.concurrent.ScheduledFuture<?> running = beat;
			beat = null;
			if (running != null) running.cancel(false);
			Long start = buildStarts.remove(envId);
			long seconds = start == null ? 0 :
				(System.currentTimeMillis() - start + 500) / 1000;
			if (error == null) {
				// Said only after a real build: a check of a built environment
				// has already been announced, and "ready after 0 s" is noise.
				if (seconds > 2) {
					say("scikit-ops: " + envLabel(envId) + " is ready, " +
						"after " + elapsed(seconds));
				}
			}
			else {
				say("scikit-ops: preparing " + envLabel(envId) + " " +
					"failed after " + elapsed(seconds) + ": " + error.getMessage());
			}
			org.scijava.task.Task task = building.getAndSet(null);
			if (task == null) return;
			if (error != null) task.setStatusMessage("Failed: " + error.getMessage());
			task.finish();
		}
	}

	// -- the on-disk cache --

	/**
	 * Where the description is cached, keyed by the state of the ops tree.
	 * <p>
	 * The key is a hash over every op module's path, size and modification
	 * time. That is cheap -- a directory walk, no imports -- and it changes
	 * exactly when an op does, which is the point: editing an op must not
	 * leave a stale menu behind, and launching Fiji twice in a row must not
	 * cost two rounds of importing tensorflow's worth of modules.
	 */
	private File cacheFile() {
		File dir = new File(new File(System.getProperty("user.home"), ".skop"),
			"fiji");
		return new File(dir, "ops-" + treeHash() + ".json");
	}

	private String treeHash() {
		// With no checkout, the ops are whatever the recipes pin, and the
		// unpacked directory's name is already a hash of the recipes.
		List<OpCollection> collections = OpCollection.configured();
		if (runner().root() == null && collections.isEmpty()) {
			return runner().envsDir().getName();
		}
		StringBuilder sb = new StringBuilder();
		if (runner().root() == null) sb.append(runner().envsDir().getName()).append('\n');
		else collect(new File(runner().opsRoot(), "skop"), sb);
		// Another collection's ops are in the description too, so editing
		// one, or adding a collection, describes again.
		for (OpCollection collection : collections) {
			sb.append(collection).append('\n');
			collect(new File(collection.srcRoot(), collection.pkg()), sb);
		}
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-1");
			byte[] hash = digest.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder();
			for (int i = 0; i < 8; i++) hex.append(String.format("%02x", hash[i]));
			return hex.toString();
		}
		catch (Exception exc) {
			// No hash means no cache, which is slow rather than wrong.
			return "nohash";
		}
	}

	private static void collect(File file, StringBuilder into) {
		if (file.isDirectory()) {
			File[] children = file.listFiles();
			if (children == null) return;
			java.util.Arrays.sort(children);
			for (File child : children) collect(child, into);
		}
		else if (file.getName().endsWith(".py")) {
			into.append(file.getPath()).append(':').append(file.length())
				.append(':').append(file.lastModified()).append('\n');
		}
	}

	private Description readCache(File cache) {
		if (!cache.isFile()) return null;
		try {
			String json = new String(Files.readAllBytes(cache.toPath()),
				StandardCharsets.UTF_8);
			Map<String, Object> data = Wire.asMap(Json.parseJson(json), "cache");
			return Description.fromJson(data);
		}
		catch (Exception exc) {
			// A cache that cannot be read is a cache that is not there.
			log.debug("Ignoring unreadable op cache " + cache, exc);
			return null;
		}
	}

	private void writeCache(File cache, Description found) {
		try {
			File dir = cache.getParentFile();
			if (dir != null) dir.mkdirs();
			// Note: what is written is the JSON that arrived, not a
			// re-serialization of what this side happens to model -- so a
			// field a newer skop added survives being cached.
			Files.write(cache.toPath(),
				Json.toJson(found.toJson()).getBytes(StandardCharsets.UTF_8));
			purgeStale(cache);
		}
		catch (IOException exc) {
			log.debug("Could not cache the op description at " + cache, exc);
		}
	}

	/** Removes the descriptions of ops trees that no longer exist. */
	private static void purgeStale(File current) {
		File[] siblings = current.getParentFile().listFiles();
		if (siblings == null) return;
		for (File sibling : siblings) {
			if (sibling.getName().startsWith("ops-") &&
				sibling.getName().endsWith(".json") && !sibling.equals(current))
			{
				sibling.delete();
			}
		}
	}

}
