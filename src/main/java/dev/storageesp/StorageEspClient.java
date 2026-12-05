package dev.storageesp;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;

/**
 * Storage ESP (debug build with 3 draw modes).
 *  B = toggle ESP on/off
 *  N = cycle draw mode: 1 Gizmos@BEFORE_GIZMOS, 2 Gizmos@END_EXTRACTION, 3 custom pipeline
 * A WHITE TEST BOX is always drawn 2 blocks east of you while DEBUG is true.
 */
public class StorageEspClient implements ClientModInitializer {
	public static final String MOD_ID = "storageesp";

	private static final boolean DEBUG = true;

	private static final int SCAN_INTERVAL_TICKS = 10;
	private static final int MAX_BOXES = 1500;
	private static final double MAX_DISTANCE = 128.0;
	private static final boolean SHOW_ENDER_CHESTS = true;
	private static final float OUTLINE_WIDTH = 2.5f;
	private static final int FILL_ALPHA = 90; // 0-255

	private static final int COLOR_CHEST   = 0xFF9919;
	private static final int COLOR_TRAPPED = 0xFF2626;
	private static final int COLOR_BARREL  = 0xF2E626;
	private static final int COLOR_SHULKER = 0xBF40FF;
	private static final int COLOR_ENDER   = 0x26E6E6;

	private static final String[] MODE_NAMES = {
		"1/3 Gizmos @ BEFORE_GIZMOS", "2/3 Gizmos @ END_EXTRACTION", "3/3 custom pipeline"
	};

	// ---- custom pipeline (mode 3), from the Fabric 26.1.2 docs ----
	private static final RenderPipeline FILLED_THROUGH_WALLS = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(MOD_ID, "pipeline/esp_filled_through_walls"))
			.withDepthStencilState(Optional.empty())
			.build()
	);
	private static final ByteBufferBuilder ALLOCATOR = new ByteBufferBuilder(RenderType.SMALL_BUFFER_SIZE);
	private static final Vector4f COLOR_MODULATOR = new Vector4f(1f, 1f, 1f, 1f);
	private static final Vector3f MODEL_OFFSET = new Vector3f();
	private static final Matrix4f TEXTURE_MATRIX = new Matrix4f();
	private MappableRingBuffer vertexBuffer;

	private KeyMapping toggleKey;
	private KeyMapping modeKey;
	private boolean enabled = true;
	private int mode = 0;
	private int tickCounter = 0;
	private int lastCount = -1;

	private volatile List<EspBox> boxes = List.of();

	private record EspBox(double x, double y, double z, double size, int rgb) { }

	@Override
	public void onInitializeClient() {
		KeyMapping.Category category = KeyMapping.Category.register(
			Identifier.fromNamespaceAndPath(MOD_ID, "main")
		);
		toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
			"key.storageesp.toggle", InputConstants.Type.KEYSYM, InputConstants.KEY_B, category));
		modeKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
			"key.storageesp.mode", InputConstants.Type.KEYSYM, InputConstants.KEY_N, category));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (toggleKey.consumeClick()) {
				enabled = !enabled;
				if (!enabled) {
					boxes = List.of();
				}
				say(client, "Storage ESP: " + (enabled ? "ON" : "OFF"));
			}
			while (modeKey.consumeClick()) {
				mode = (mode + 1) % MODE_NAMES.length;
				say(client, "Storage ESP draw mode " + MODE_NAMES[mode]);
			}

			if (!enabled || client.level == null || client.player == null) {
				boxes = List.of();
				return;
			}
			if (++tickCounter % SCAN_INTERVAL_TICKS == 0) {
				scan(client);
			}
		});

		LevelRenderEvents.BEFORE_GIZMOS.register(context -> {
			if (mode == 0) drawGizmos();
		});
		LevelRenderEvents.END_EXTRACTION.register(context -> {
			if (mode == 1) drawGizmos();
		});
		LevelRenderEvents.AFTER_TRANSLUCENT_TERRAIN.register(context -> {
			if (mode == 2) renderAndDraw(context);
		});

		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> close());
	}

	private static void say(Minecraft client, String text) {
		if (client.player != null) {
			client.player.sendSystemMessage(Component.literal(text)); // local only
		}
	}

	/** Real boxes plus (in DEBUG) a white test box next to the player. */
	private List<EspBox> currentBoxes() {
		List<EspBox> list = boxes;
		if (!DEBUG) {
			return list;
		}
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null) {
			return list;
		}
		List<EspBox> withTest = new ArrayList<>(list);
		withTest.add(new EspBox(p.getBlockX() + 2, p.getBlockY(), p.getBlockZ(), 1.0, 0xFFFFFF));
		return withTest;
	}

	// ------------------------------------------------------------------
	// Modes 1 & 2: vanilla Gizmos
	// ------------------------------------------------------------------
	private void drawGizmos() {
		if (!enabled) {
			return;
		}
		for (EspBox b : currentBoxes()) {
			int stroke = 0xFF000000 | b.rgb();
			int fill = (FILL_ALPHA << 24) | b.rgb();
			Gizmos.cuboid(
				new AABB(b.x(), b.y(), b.z(), b.x() + b.size(), b.y() + b.size(), b.z() + b.size()),
				GizmoStyle.strokeAndFill(stroke, OUTLINE_WIDTH, fill)
			).setAlwaysOnTop();
		}
	}

	// ------------------------------------------------------------------
	// Scan
	// ------------------------------------------------------------------
	private void scan(Minecraft mc) {
		ClientLevel level = mc.level;
		LocalPlayer player = mc.player;
		if (level == null || player == null) {
			return;
		}

		int range = mc.options.renderDistance().get();
		int pcx = player.getBlockX() >> 4;
		int pcz = player.getBlockZ() >> 4;
		double maxDistSq = MAX_DISTANCE * MAX_DISTANCE;

		List<EspBox> out = new ArrayList<>();

		outer:
		for (int cx = pcx - range; cx <= pcx + range; cx++) {
			for (int cz = pcz - range; cz <= pcz + range; cz++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
				if (chunk == null) {
					continue;
				}
				for (BlockEntity be : chunk.getBlockEntities().values()) {
					int rgb = colorFor(be);
					if (rgb < 0) {
						continue;
					}
					int x = be.getBlockPos().getX();
					int y = be.getBlockPos().getY();
					int z = be.getBlockPos().getZ();
					double dx = x + 0.5 - player.getX();
					double dy = y + 0.5 - player.getY();
					double dz = z + 0.5 - player.getZ();
					if (dx * dx + dy * dy + dz * dz > maxDistSq) {
						continue;
					}
					out.add(new EspBox(x, y, z, 1.0, rgb));
					if (out.size() >= MAX_BOXES) {
						break outer;
					}
				}
			}
		}
		boxes = List.copyOf(out);

		if (DEBUG && out.size() != lastCount) {
			lastCount = out.size();
			say(mc, "Storage ESP: scan found " + out.size() + " containers");
		}
	}

	private static int colorFor(BlockEntity be) {
		if (be instanceof TrappedChestBlockEntity) return COLOR_TRAPPED;
		if (be instanceof ChestBlockEntity) return COLOR_CHEST;
		if (be instanceof BarrelBlockEntity) return COLOR_BARREL;
		if (be instanceof ShulkerBoxBlockEntity) return COLOR_SHULKER;
		if (SHOW_ENDER_CHESTS && be instanceof EnderChestBlockEntity) return COLOR_ENDER;
		return -1;
	}

	// ------------------------------------------------------------------
	// Mode 3: custom render pipeline (Fabric docs 26.1.2)
	// ------------------------------------------------------------------
	private void renderAndDraw(LevelRenderContext context) {
		if (!enabled) {
			return;
		}
		List<EspBox> snapshot = currentBoxes();
		if (snapshot.isEmpty()) {
			return;
		}

		PoseStack matrices = context.poseStack();
		Vec3 camera = context.levelState().cameraRenderState.pos;

		matrices.pushPose();
		matrices.translate(-camera.x, -camera.y, -camera.z);

		BufferBuilder buffer = new BufferBuilder(
			ALLOCATOR, FILLED_THROUGH_WALLS.getVertexFormatMode(), FILLED_THROUGH_WALLS.getVertexFormat());

		final float pad = 0.002f;
		for (EspBox b : snapshot) {
			float r = ((b.rgb() >> 16) & 0xFF) / 255f;
			float g = ((b.rgb() >> 8) & 0xFF) / 255f;
			float bl = (b.rgb() & 0xFF) / 255f;
			addFilledBox(matrices.last().pose(), buffer,
				(float) b.x() - pad, (float) b.y() - pad, (float) b.z() - pad,
				(float) (b.x() + b.size()) + pad, (float) (b.y() + b.size()) + pad, (float) (b.z() + b.size()) + pad,
				r, g, bl, 0.4f);
		}

		matrices.popPose();

		MeshData built = buffer.buildOrThrow();
		MeshData.DrawState ds = built.drawState();
		VertexFormat format = ds.format();
		GpuBuffer vertices = upload(ds, format, built);
		draw(Minecraft.getInstance(), FILLED_THROUGH_WALLS, built, ds, vertices, format);
		vertexBuffer.rotate();
	}

	private static void addFilledBox(Matrix4fc m, BufferBuilder buffer,
									 float minX, float minY, float minZ,
									 float maxX, float maxY, float maxZ,
									 float r, float g, float b, float a) {
		buffer.addVertex(m, minX, minY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, minY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, maxY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, minX, maxY, maxZ).setColor(r, g, b, a);

		buffer.addVertex(m, maxX, minY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, minX, minY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, minX, maxY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, maxY, minZ).setColor(r, g, b, a);

		buffer.addVertex(m, minX, minY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, minX, minY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, minX, maxY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, minX, maxY, minZ).setColor(r, g, b, a);

		buffer.addVertex(m, maxX, minY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, minY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, maxY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, maxY, maxZ).setColor(r, g, b, a);

		buffer.addVertex(m, minX, maxY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, maxY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, maxY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, minX, maxY, minZ).setColor(r, g, b, a);

		buffer.addVertex(m, minX, minY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, minY, minZ).setColor(r, g, b, a);
		buffer.addVertex(m, maxX, minY, maxZ).setColor(r, g, b, a);
		buffer.addVertex(m, minX, minY, maxZ).setColor(r, g, b, a);
	}

	private GpuBuffer upload(MeshData.DrawState drawParameters, VertexFormat format, MeshData builtBuffer) {
		int vertexBufferSize = drawParameters.vertexCount() * format.getVertexSize();

		if (vertexBuffer == null || vertexBuffer.size() < vertexBufferSize) {
			if (vertexBuffer != null) {
				vertexBuffer.close();
			}
			vertexBuffer = new MappableRingBuffer(
				() -> MOD_ID + " storage esp buffer",
				GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE,
				vertexBufferSize);
		}

		CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
		try (GpuBuffer.MappedView mappedView = commandEncoder.mapBuffer(
			vertexBuffer.currentBuffer().slice(0, builtBuffer.vertexBuffer().remaining()), false, true)) {
			MemoryUtil.memCopy(builtBuffer.vertexBuffer(), mappedView.data());
		}
		return vertexBuffer.currentBuffer();
	}

	private static void draw(Minecraft client, RenderPipeline pipeline, MeshData builtBuffer,
							 MeshData.DrawState drawParameters, GpuBuffer vertices, VertexFormat format) {
		GpuBuffer indices;
		VertexFormat.IndexType indexType;

		if (pipeline.getVertexFormatMode() == VertexFormat.Mode.QUADS) {
			builtBuffer.sortQuads(ALLOCATOR, RenderSystem.getProjectionType().vertexSorting());
			indices = pipeline.getVertexFormat().uploadImmediateIndexBuffer(builtBuffer.indexBuffer());
			indexType = builtBuffer.drawState().indexType();
		} else {
			RenderSystem.AutoStorageIndexBuffer shapeIndexBuffer =
				RenderSystem.getSequentialBuffer(pipeline.getVertexFormatMode());
			indices = shapeIndexBuffer.getBuffer(drawParameters.indexCount());
			indexType = shapeIndexBuffer.type();
		}

		GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
			.writeTransform(RenderSystem.getModelViewMatrix(), COLOR_MODULATOR, MODEL_OFFSET, TEXTURE_MATRIX);

		try (RenderPass renderPass = RenderSystem.getDevice()
			.createCommandEncoder()
			.createRenderPass(
				() -> MOD_ID + " storage esp rendering",
				client.getMainRenderTarget().getColorTextureView(), OptionalInt.empty(),
				client.getMainRenderTarget().getDepthTextureView(), OptionalDouble.empty())) {

			renderPass.setPipeline(pipeline);
			RenderSystem.bindDefaultUniforms(renderPass);
			renderPass.setUniform("DynamicTransforms", dynamicTransforms);
			renderPass.setVertexBuffer(0, vertices);
			renderPass.setIndexBuffer(indices, indexType);

			//noinspection ConstantValue
			renderPass.drawIndexed(0 / format.getVertexSize(), 0, drawParameters.indexCount(), 1);
		}

		builtBuffer.close();
	}

	private void close() {
		ALLOCATOR.close();
		if (vertexBuffer != null) {
			vertexBuffer.close();
			vertexBuffer = null;
		}
	}
}
