package com.wangzi5151.myminiword.world;

import android.opengl.GLES20;

import com.wangzi5151.myminiword.Diag;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

public class World {
    public static final int DEFAULT_VIEW_RADIUS = 7;
    public static final int TRACK_Y = 46;
    private static final int MIN_RADIUS = 4;
    private static final int MAX_RADIUS = 12;
    private static final int WORKERS = Math.max(2, Math.min(4,
            Runtime.getRuntime().availableProcessors() - 1));
    private static final int UPLOAD_BUDGET = 3;

    private final TerrainGenerator generator;
    private final CityGenerator cityGenerator;
    private final ConcurrentHashMap<Long, Chunk> chunks = new ConcurrentHashMap<>();

    private static final Comparator<long[]> NEAREST_FIRST = new Comparator<long[]>() {
        @Override
        public int compare(long[] a, long[] b) {
            return Long.compare(a[2], b[2]);
        }
    };
    private final java.util.concurrent.PriorityBlockingQueue<long[]> genQueue =
            new java.util.concurrent.PriorityBlockingQueue<>(64, NEAREST_FIRST);
    private final java.util.Set<Long> genSet = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.PriorityBlockingQueue<long[]> meshQueue =
            new java.util.concurrent.PriorityBlockingQueue<>(64, NEAREST_FIRST);
    private final java.util.Set<Long> meshSet = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Chunk> deleteQueue = new ConcurrentLinkedQueue<>();
    // Chunks with freshly meshed data waiting for GL upload (drained each frame).
    private final ConcurrentLinkedQueue<Chunk> uploadQueue = new ConcurrentLinkedQueue<>();
    private final java.util.Set<Long> uploadSet = ConcurrentHashMap.newKeySet();

    // Reusable direct buffers for glBufferData copies (GL thread only).
    private ByteBuffer uploadFbb = ByteBuffer.allocateDirect(16384).order(ByteOrder.nativeOrder());
    private FloatBuffer uploadFbuf = uploadFbb.asFloatBuffer();
    private ByteBuffer uploadSbb = ByteBuffer.allocateDirect(16384).order(ByteOrder.nativeOrder());
    private ShortBuffer uploadSbuf = uploadSbb.asShortBuffer();
    private static final int[] ONE_ID = new int[1];

    private volatile Chunk[] snapshot = new Chunk[0];
    private volatile boolean snapshotDirty = true;

    private volatile int viewRadius = DEFAULT_VIEW_RADIUS;
    private volatile int centerCX = Integer.MIN_VALUE;
    private volatile int centerCZ = Integer.MIN_VALUE;

    private final AtomicInteger generatedCount = new AtomicInteger(0);
    private final AtomicInteger initialGoal = new AtomicInteger(1);
    private volatile boolean spawnReady = false;
    private volatile boolean running = true;

    private final java.io.File saveFile;
    private final ConcurrentHashMap<Long, ConcurrentHashMap<Integer, Byte>> chunkEdits = new ConcurrentHashMap<>();
    private static final int SAVE_MAGIC = 0x5348_4145; // "SHAE"

    private final ExecutorService saveExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "world-save");
            t.setDaemon(true);
            return t;
        }
    });
    private volatile Future<?> lastSave;

    public World(final long seed) {
        this(seed, null);
    }

    public World(final long seed, java.io.File saveFile) {
        this(seed, saveFile, true);
    }

    World(final long seed, java.io.File saveFile, boolean startWorkers) {
        this.saveFile = saveFile;
        generator = new TerrainGenerator(seed);
        cityGenerator = new CityGenerator(generator);
        loadEdits();
        initialGoal.set(countInRadius(0, 0, DEFAULT_VIEW_RADIUS));
        setCenter(0, 0);
        if (startWorkers) {
            for (int w = 0; w < WORKERS; w++) {
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        workerLoop();
                    }
                }, "chunk-worker-" + w);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                t.setDaemon(true);
                t.start();
            }
        }
    }

    void putChunkForTest(Chunk c) {
        applyEdits(c.cx, c.cz, c);
        chunks.put(key(c.cx, c.cz), c);
        snapshotDirty = true;
    }

    private void workerLoop() {
        long[] t;
        while (running) {
            try {
                if ((t = genQueue.poll()) != null) {
                    genSet.remove(key((int) t[0], (int) t[1]));
                    generateChunk((int) t[0], (int) t[1]);
                    continue;
                }
                if ((t = meshQueue.poll()) != null) {
                    meshSet.remove(key((int) t[0], (int) t[1]));
                    Chunk c = chunks.get(key((int) t[0], (int) t[1]));
                    if (c != null && c.generated) {
                        ChunkMesh.build(World.this, c);
                        enqueueUpload(c);
                    }
                    continue;
                }
                Thread.sleep(4);
            } catch (Throwable e) {
                Diag.setError(e);
            }
        }
    }

    private void generateChunk(int cx, int cz) {
        int cdx = cx - centerCX, cdz = cz - centerCZ;
        int limit = viewRadius + 2;
        if (cdx * cdx + cdz * cdz > limit * limit) return;
        long k = key(cx, cz);
        Chunk c = chunks.get(k);
        if (c == null) {
            c = new Chunk(cx, cz);
            Chunk prev = chunks.putIfAbsent(k, c);
            if (prev != null) c = prev;
        }
        if (c.generated) return;
        generator.generate(c);
        cityGenerator.populate(c, cx * Chunk.SIZE_X, cz * Chunk.SIZE_Z);
        cityGenerator.rails(c, cx * Chunk.SIZE_X, cz * Chunk.SIZE_Z);
        applyEdits(cx, cz, c);
        c.generated = true;
        generatedCount.incrementAndGet();
        snapshotDirty = true;
        if (cx == 0 && cz == 0) spawnReady = true;
        enqueueMesh(cx, cz);
        enqueueMesh(cx - 1, cz);
        enqueueMesh(cx + 1, cz);
        enqueueMesh(cx, cz - 1);
        enqueueMesh(cx, cz + 1);
    }

    private static long key(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xffffffffL);
    }

    private static int countInRadius(int ccx, int ccz, int r) {
        int n = 0;
        int r2 = r * r;
        for (int dx = -r; dx <= r; dx++)
            for (int dz = -r; dz <= r; dz++)
                if (dx * dx + dz * dz <= r2) n++;
        return n;
    }

    public void setViewRadius(int r) {
        if (r < MIN_RADIUS) r = MIN_RADIUS;
        if (r > MAX_RADIUS) r = MAX_RADIUS;
        if (r == viewRadius) return;
        viewRadius = r;
        int oldCX = centerCX, oldCZ = centerCZ;
        centerCX = Integer.MIN_VALUE;
        setCenter(oldCX, oldCZ);
    }

    public void setCenter(float worldX, float worldZ) {
        setCenter((int) Math.floor(worldX) >> 4, (int) Math.floor(worldZ) >> 4);
    }

    private void setCenter(int ccx, int ccz) {
        if (ccx == centerCX && ccz == centerCZ) return;
        centerCX = ccx;
        centerCZ = ccz;
        int r = viewRadius;
        int r2 = r * r;
        int unloadR = r + 3;
        int unloadR2 = unloadR * unloadR;

        for (int ring = 0; ring <= r; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                    if (dx * dx + dz * dz > r2) continue;
                    int cx = ccx + dx, cz = ccz + dz;
                    long k = key(cx, cz);
                    if (!chunks.containsKey(k) && genSet.add(k)) {
                        genQueue.add(new long[]{cx, cz, dx * (long) dx + dz * (long) dz});
                    }
                }
            }
        }

        java.util.Iterator<java.util.Map.Entry<Long, Chunk>> it = chunks.entrySet().iterator();
        while (it.hasNext()) {
            java.util.Map.Entry<Long, Chunk> e = it.next();
            Chunk c = e.getValue();
            int dx = c.cx - ccx, dz = c.cz - ccz;
            if (dx * dx + dz * dz > unloadR2) {
                it.remove();
                snapshotDirty = true;
                deleteQueue.add(c);
            }
        }
        snapshotDirty = true;
    }

    private void enqueueMesh(int cx, int cz) {
        long k = key(cx, cz);
        if (chunks.containsKey(k) && meshSet.add(k)) {
            int dx = cx - centerCX, dz = cz - centerCZ;
            meshQueue.add(new long[]{cx, cz, dx * (long) dx + dz * (long) dz});
        }
    }

    private void enqueueUpload(Chunk c) {
        long k = key(c.cx, c.cz);
        if (uploadSet.add(k)) {
            uploadQueue.add(c);
        }
    }

    public boolean isSpawnReady() {
        return spawnReady;
    }

    public boolean isChunkGenerated(int cx, int cz) {
        Chunk c = chunks.get(key(cx, cz));
        return c != null && c.generated;
    }

    public void resetWorld() {
        chunkEdits.clear();
        if (saveFile != null && saveFile.exists()) saveFile.delete();
        for (Chunk c : chunks.values()) {
            c.generated = false;
            int dx = c.cx - centerCX, dz = c.cz - centerCZ;
            if (genSet.add(key(c.cx, c.cz))) {
                genQueue.add(new long[]{c.cx, c.cz, dx * (long) dx + dz * (long) dz});
            }
        }
        generatedCount.set(0);
        spawnReady = false;
        snapshotDirty = true;
    }

    public float getProgress() {
        int goal = initialGoal.get();
        if (goal <= 0) return 1f;
        return Math.min(1f, (float) generatedCount.get() / goal);
    }

    public int getLoadedCount() {
        return chunks.size();
    }

    public Chunk[] getRenderChunks() {
        if (snapshotDirty) {
            List<Chunk> list = new ArrayList<>(chunks.values());
            snapshot = list.toArray(new Chunk[0]);
            snapshotDirty = false;
        }
        return snapshot;
    }

    /** Copies the 3x3 chunk neighbourhood (missing entries are null) for meshing. */
    public void getNeighborChunks(int cx, int cz, Chunk[] out) {
        int i = 0;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                Chunk c = chunks.get(key(cx + dx, cz + dz));
                out[i++] = (c != null && c.generated) ? c : null;
            }
        }
    }

    public TerrainGenerator getGenerator() {
        return generator;
    }

    public int getBiomeId(int x, int z) {
        return generator.biomeIdAt(x, z);
    }

    public String getBiomeName(int x, int z) {
        return generator.biomeAt(x, z).name;
    }

    /** Natural terrain height (ignores edits/buildings). */
    public int getTerrainHeight(int x, int z) {
        return generator.surfaceHeight(x, z);
    }

    public int getBlock(int x, int y, int z) {
        if (y < 0 || y >= Chunk.SIZE_Y) return 0;
        Chunk c = chunks.get(key(x >> 4, z >> 4));
        if (c == null || !c.generated) return 0;
        return c.get(x & 15, y, z & 15);
    }

    public void setBlock(int x, int y, int z, int id) {
        if (y < 0 || y >= Chunk.SIZE_Y) return;
        int cx = x >> 4, cz = z >> 4;
        Chunk c = chunks.get(key(cx, cz));
        if (c == null || !c.generated) return;
        c.set(x & 15, y, z & 15, (byte) id);
        recordEdit(cx, cz, Chunk.index(x & 15, y, z & 15), (byte) id);
        enqueueMesh(cx, cz);
        // Neighbour chunks only need a rebuild when the edit sits on a chunk edge.
        int lx = x & 15, lz = z & 15;
        if (lx == 0) enqueueMesh(cx - 1, cz);
        if (lx == 15) enqueueMesh(cx + 1, cz);
        if (lz == 0) enqueueMesh(cx, cz - 1);
        if (lz == 15) enqueueMesh(cx, cz + 1);
    }

    // ---- GL thread operations ----

    public void processDeletions() {
        Chunk c;
        while ((c = deleteQueue.poll()) != null) {
            deleteBatches(c.opaqueBatches);
            deleteBatches(c.transparentBatches);
            deleteBatches(c.liquidBatches);
        }
    }

    private static void deleteBatches(Chunk.GlBatch[] batches) {
        for (Chunk.GlBatch b : batches) {
            if (b == null) continue;
            if (b.vbo != -1) { ONE_ID[0] = b.vbo; GLES20.glDeleteBuffers(1, ONE_ID, 0); b.vbo = -1; }
            if (b.ibo != -1) { ONE_ID[0] = b.ibo; GLES20.glDeleteBuffers(1, ONE_ID, 0); b.ibo = -1; }
        }
    }

    public void uploadPending() {
        int budget = UPLOAD_BUDGET;
        long start = System.nanoTime();
        Chunk c;
        while (budget > 0 && (c = uploadQueue.poll()) != null) {
            uploadSet.remove(key(c.cx, c.cz));
            if (chunks.get(key(c.cx, c.cz)) != c) continue; // deleted; pending data is dropped
            MeshData om = c.opaqueMesh.get();
            if (om != null) {
                c.opaqueBatches = uploadBatches(c.opaqueBatches, om);
                c.countOpaque = om.indexCount();
                c.opaqueMesh.compareAndSet(om, null);
            }
            MeshData tm = c.transparentMesh.get();
            if (tm != null) {
                c.transparentBatches = uploadBatches(c.transparentBatches, tm);
                c.countTransparent = tm.indexCount();
                c.transparentMesh.compareAndSet(tm, null);
            }
            MeshData lm = c.liquidMesh.get();
            if (lm != null) {
                c.liquidBatches = uploadBatches(c.liquidBatches, lm);
                c.countLiquid = lm.indexCount();
                c.liquidMesh.compareAndSet(lm, null);
            }
            budget--;
            // Cap the per-frame upload time so heavy chunks cannot hitch the frame.
            if ((System.nanoTime() - start) > 4_000_000L) break;
        }
    }

    private Chunk.GlBatch[] uploadBatches(Chunk.GlBatch[] old, MeshData md) {
        Chunk.GlBatch[] next = new Chunk.GlBatch[md.parts.length];
        for (int i = 0; i < md.parts.length; i++) {
            Chunk.GlBatch b = i < old.length ? old[i] : new Chunk.GlBatch();
            MeshData.Part part = md.parts[i];
            b.vbo = uploadVertices(b.vbo, part.vertices);
            b.ibo = uploadIndices(b.ibo, part.indices);
            b.count = part.indices.length;
            next[i] = b;
        }
        for (int i = md.parts.length; i < old.length; i++) {
            Chunk.GlBatch b = old[i];
            if (b == null) continue;
            if (b.vbo != -1) GLES20.glDeleteBuffers(1, new int[]{b.vbo}, 0);
            if (b.ibo != -1) GLES20.glDeleteBuffers(1, new int[]{b.ibo}, 0);
        }
        return next;
    }

    private int uploadVertices(int vbo, float[] data) {
        if (vbo == -1) {
            int[] ids = new int[1];
            GLES20.glGenBuffers(1, ids, 0);
            vbo = ids[0];
        }
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
        FloatBuffer buf = floatBuf(data.length);
        buf.put(data);
        buf.position(0);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, data.length * 4, buf, GLES20.GL_STATIC_DRAW);
        return vbo;
    }

    private int uploadIndices(int ibo, short[] data) {
        if (ibo == -1) {
            int[] ids = new int[1];
            GLES20.glGenBuffers(1, ids, 0);
            ibo = ids[0];
        }
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, ibo);
        ShortBuffer buf = shortBuf(data.length);
        buf.put(data);
        buf.position(0);
        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, data.length * 2, buf, GLES20.GL_STATIC_DRAW);
        return ibo;
    }

    private FloatBuffer floatBuf(int floats) {
        int bytes = floats * 4;
        if (uploadFbb.capacity() < bytes) {
            uploadFbb = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
            uploadFbuf = uploadFbb.asFloatBuffer();
        }
        uploadFbuf.clear();
        return uploadFbuf;
    }

    private ShortBuffer shortBuf(int shorts) {
        int bytes = shorts * 2;
        if (uploadSbb.capacity() < bytes) {
            uploadSbb = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
            uploadSbuf = uploadSbb.asShortBuffer();
        }
        uploadSbuf.clear();
        return uploadSbuf;
    }

    private void recordEdit(int cx, int cz, int localIndex, byte id) {
        ConcurrentHashMap<Integer, Byte> m = chunkEdits.get(key(cx, cz));
        if (m == null) {
            m = new ConcurrentHashMap<>();
            ConcurrentHashMap<Integer, Byte> prev = chunkEdits.putIfAbsent(key(cx, cz), m);
            if (prev != null) m = prev;
        }
        m.put(localIndex, id);
    }

    private void applyEdits(int cx, int cz, Chunk c) {
        ConcurrentHashMap<Integer, Byte> m = chunkEdits.get(key(cx, cz));
        if (m == null || m.isEmpty()) return;
        for (java.util.Map.Entry<Integer, Byte> e : m.entrySet()) {
            int idx = e.getKey();
            if (idx >= 0 && idx < c.blocks.length) c.blocks[idx] = e.getValue();
        }
    }

    private void loadEdits() {
        if (saveFile == null || !saveFile.exists()) return;
        java.io.DataInputStream in = null;
        try {
            in = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(saveFile)));
            if (in.readInt() != SAVE_MAGIC) return;
            int nChunks = in.readInt();
            for (int i = 0; i < nChunks; i++) {
                long ck = in.readLong();
                int n = in.readInt();
                ConcurrentHashMap<Integer, Byte> m = new ConcurrentHashMap<>();
                for (int j = 0; j < n; j++) {
                    int idx = in.readInt();
                    byte id = in.readByte();
                    m.put(idx, id);
                }
                chunkEdits.put(ck, m);
            }
        } catch (Throwable e) {
            Diag.setError(e);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (java.io.IOException ignored) {
                }
            }
        }
    }

    public Future<?> save() {
        if (saveFile == null || chunkEdits.isEmpty()) return null;
        // Snapshot inside the worker thread so the GL thread never pays the boxing cost.
        Future<?> future = saveExecutor.submit(new Runnable() {
            @Override
            public void run() {
                java.io.DataOutputStream out = null;
                try {
                    java.io.File tmp = new java.io.File(saveFile.getAbsolutePath() + ".tmp");
                    out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(tmp)));
                    out.writeInt(SAVE_MAGIC);
                    out.writeInt(chunkEdits.size());
                    for (java.util.Map.Entry<Long, ConcurrentHashMap<Integer, Byte>> e : chunkEdits.entrySet()) {
                        ConcurrentHashMap<Integer, Byte> m = e.getValue();
                        out.writeLong(e.getKey());
                        out.writeInt(m.size());
                        for (java.util.Map.Entry<Integer, Byte> be : m.entrySet()) {
                            out.writeInt(be.getKey());
                            out.writeByte(be.getValue());
                        }
                    }
                    out.flush();
                    out.close();
                    out = null;
                    tmp.renameTo(saveFile);
                } catch (Throwable e) {
                    Diag.setError(e);
                } finally {
                    if (out != null) {
                        try {
                            out.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        });
        lastSave = future;
        return future;
    }

    public boolean flushSave(long timeoutMs) {
        Future<?> future = lastSave;
        if (future == null) return true;
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            Diag.setError(e.getCause());
            return false;
        }
    }

    public boolean saveAndWait(long timeoutMs) {
        save();
        return flushSave(timeoutMs);
    }

    public void shutdown() {
        running = false;
        saveExecutor.shutdown();
        try {
            if (!saveExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                saveExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            saveExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // ---- Raycast ----
    public int hitX, hitY, hitZ, hitFace;
    public boolean hasHit;

    public boolean raycast(float ox, float oy, float oz, float dx, float dy, float dz, float maxDist) {
        hasHit = false;
        int x = (int) Math.floor(ox);
        int y = (int) Math.floor(oy);
        int z = (int) Math.floor(oz);

        int stepX = dx > 0 ? 1 : -1;
        int stepY = dy > 0 ? 1 : -1;
        int stepZ = dz > 0 ? 1 : -1;

        float tDeltaX = dx == 0 ? Float.MAX_VALUE : Math.abs(1f / dx);
        float tDeltaY = dy == 0 ? Float.MAX_VALUE : Math.abs(1f / dy);
        float tDeltaZ = dz == 0 ? Float.MAX_VALUE : Math.abs(1f / dz);

        float tMaxX = dx == 0 ? Float.MAX_VALUE : (dx > 0 ? (x + 1 - ox) : (ox - x)) * tDeltaX;
        float tMaxY = dy == 0 ? Float.MAX_VALUE : (dy > 0 ? (y + 1 - oy) : (oy - y)) * tDeltaY;
        float tMaxZ = dz == 0 ? Float.MAX_VALUE : (dz > 0 ? (z + 1 - oz) : (oz - z)) * tDeltaZ;

        int face = -1;
        float t = 0f;

        while (t <= maxDist) {
            int id = getBlock(x, y, z);
            if (id != 0 && BlockType.isSolid(id)) {
                hitX = x;
                hitY = y;
                hitZ = z;
                hitFace = face;
                hasHit = true;
                return true;
            }
            if (tMaxX < tMaxY && tMaxX < tMaxZ) {
                x += stepX;
                t = tMaxX;
                tMaxX += tDeltaX;
                face = stepX > 0 ? BlockType.FACE_NX : BlockType.FACE_PX;
            } else if (tMaxY < tMaxZ) {
                y += stepY;
                t = tMaxY;
                tMaxY += tDeltaY;
                face = stepY > 0 ? BlockType.FACE_NY : BlockType.FACE_PY;
            } else {
                z += stepZ;
                t = tMaxZ;
                tMaxZ += tDeltaZ;
                face = stepZ > 0 ? BlockType.FACE_NZ : BlockType.FACE_PZ;
            }
        }
        return false;
    }

    public int cityGroundHeight(int index) {
        return cityGenerator.groundHeight(index);
    }

    /** Topmost solid block (water and plants are skipped). */
    public int getSurfaceHeight(int x, int z) {
        for (int y = Chunk.SIZE_Y - 1; y >= 0; y--) {
            int id = getBlock(x, y, z);
            if (id != 0 && BlockType.isSolid(id)) return y;
        }
        return 1;
    }
}
