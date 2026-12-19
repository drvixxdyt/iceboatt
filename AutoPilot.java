package com.iceboat;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/**
 * Prowadzi łódkę środkiem lodu, zawsze w kierunku toru.
 *
 * Przy włączeniu zapamiętuje KIERUNEK TORU (w którą stronę jedzie wyścig).
 * Ten kierunek wolno podąża za zakrętami toru, ale nie zależy od aktualnej
 * prędkości ani obrotu łódki - dlatego zderzenie z innym graczem nie zmienia
 * kierunku jazdy. Po uderzeniu łódka sama wraca na kurs.
 *
 * Co tick:
 *  1. Wybiera punkt P przed łódką, wzdłuż kierunku toru.
 *  2. Od P skanuje w lewo i w prawo do krawędzi lodu -> środek toru.
 *  3. Celuje w środek (kurs ograniczony do +-MAX_DEVIATION od kierunku toru)
 *     i steruje obrotem łódki.
 *  4. Gaz włączony, dopóki prędkość WZDŁUŻ TORU < ustawiona.
 *
 * Autopilot działa tylko, gdy łódka stoi na lodzie. Poza lodem steruje gracz.
 */
public final class AutoPilot {
	/** Jak mocno "przestrzelić" kierunek dziobu, żeby skorygować poślizg (1.0 = 100% błędu). */
	private static final double DRIFT_GAIN = 1.0;
	/** Maksymalna żądana prędkość obrotu (stopnie na tick). */
	private static final double MAX_YAW_RATE = 6.0;
	/** O ile maksymalnie (stopnie) kurs może odbiegać od kierunku toru. */
	private static final double MAX_DEVIATION = 70.0;
	/** Jak szybko kierunek toru podąża za zakrętami (0..1 na tick). */
	private static final double TRACK_FOLLOW = 0.05;

	private static boolean haveLastYaw = false;
	private static float lastYaw;

	private static boolean haveTrack = false;
	private static double trackX;
	private static double trackZ;

	/** Ile ticków bez łódki, zanim autopilot sam się wyłączy (zderzenia, lagi serwera). 20 ticków = 1 s. */
	private static final int MAX_NOT_RIDING_TICKS = 60;
	private static int notRidingTicks = 0;

	private AutoPilot() {}

	public static boolean isRidingBoat(MinecraftClient mc) {
		return mc.player != null && mc.player.getVehicle() instanceof AbstractBoatEntity;
	}

	private static void reset() {
		haveLastYaw = false;
		haveTrack = false;
	}

	public static void tick(MinecraftClient mc) {
		IceBoatConfig cfg = IceBoatConfig.get();
		ClientPlayerEntity player = mc.player;
		ClientWorld world = mc.world;

		if (player == null || world == null) {
			cfg.enabled = false;
			notRidingTicks = 0;
			reset();
			return;
		}
		if (!(player.getVehicle() instanceof AbstractBoatEntity boat)) {
			// Chwilowa utrata łódki (zderzenie, lag serwera) NIE wyłącza autopilota od razu.
			haveLastYaw = false;
			if (!cfg.enabled) {
				notRidingTicks = 0;
				haveTrack = false;
			} else if (++notRidingTicks > MAX_NOT_RIDING_TICKS) {
				cfg.enabled = false;
				notRidingTicks = 0;
				haveTrack = false;
				player.sendMessage(Text.literal("§cAutopilot wyłączony - zszedłeś z łódki"), true);
			}
			return;
		}
		notRidingTicks = 0;
		if (!cfg.enabled) {
			reset();
			return;
		}
		if (boat.getControllingPassenger() != player) {
			haveLastYaw = false;
			return;
		}

		Vec3d pos = boat.getPos();
		Vec3d vel = boat.getVelocity();
		double hv = Math.hypot(vel.x, vel.z);
		int y = MathHelper.floor(pos.y + 0.05);

		// Pierwszy tick po włączeniu: zapamiętaj kierunek toru (z prędkości, a gdy stoimy - z dziobu).
		if (!haveTrack) {
			if (hv * 20.0 > 2.0) {
				trackX = vel.x / hv;
				trackZ = vel.z / hv;
			} else {
				double r = Math.toRadians(boat.getYaw());
				trackX = -Math.sin(r);
				trackZ = Math.cos(r);
			}
			haveTrack = true;
		}

		// Poza lodem oddajemy stery graczowi.
		if (!isTrack(world, pos.x, pos.z, y)) {
			haveLastYaw = false;
			return;
		}

		double dx = trackX;
		double dz = trackZ;
		double rx = -dz; // wektor "w prawo"
		double rz = dx;

		// Prędkość WZDŁUŻ toru (bloki/s). Ujemna = łódka jedzie pod prąd (np. po zderzeniu).
		double fwdSpeed = (vel.x * dx + vel.z * dz) * 20.0;

		// Punkt wyprzedzenia - jeśli leży poza lodem (zakręt), skracamy dystans.
		double look = cfg.lookahead + Math.max(0.0, fwdSpeed) * 0.1;
		double px = pos.x + dx * look;
		double pz = pos.z + dz * look;
		for (double l = look; l >= 2.0; l -= 1.0) {
			px = pos.x + dx * l;
			pz = pos.z + dz * l;
			if (isTrack(world, px, pz, y)) {
				break;
			}
		}

		// Środek lodu w poprzek toru - w punkcie wyprzedzenia i pod łódką.
		double left = scan(world, px, pz, -rx, -rz, y, cfg.maxScan);
		double right = scan(world, px, pz, rx, rz, y, cfg.maxScan);
		double centerOff = (right - left) / 2.0;
		double tcx = px + rx * centerOff;
		double tcz = pz + rz * centerOff;

		double left0 = scan(world, pos.x, pos.z, -rx, -rz, y, cfg.maxScan);
		double right0 = scan(world, pos.x, pos.z, rx, rz, y, cfg.maxScan);
		double centerOff0 = (right0 - left0) / 2.0;
		double cx = pos.x + rx * centerOff0;
		double cz = pos.z + rz * centerOff0;

		// Kierunek toru podąża za linią środkową (zakręty), ale nie za ruchem łódki.
		double sx = tcx - cx;
		double sz = tcz - cz;
		double sl = Math.hypot(sx, sz);
		if (sl > 2.0) {
			sx /= sl;
			sz /= sl;
			if (sx * dx + sz * dz > 0.5) {
				double nx = dx * (1.0 - TRACK_FOLLOW) + sx * TRACK_FOLLOW;
				double nz = dz * (1.0 - TRACK_FOLLOW) + sz * TRACK_FOLLOW;
				double nl = Math.hypot(nx, nz);
				if (nl > 1.0E-6) {
					trackX = nx / nl;
					trackZ = nz / nl;
				}
			}
		}

		// Cel: środek toru (+ ewentualne przesunięcie z ustawień).
		double tx = tcx + rx * cfg.laneOffset;
		double tz = tcz + rz * cfg.laneOffset;

		// Kierunek do celu (konwencja yaw w Minecraft: przód = (-sin, cos)),
		// ograniczony względem kierunku toru - nigdy nie zawracamy.
		double trackBearing = Math.toDegrees(Math.atan2(-dx, dz));
		double toTarget = Math.toDegrees(Math.atan2(-(tx - pos.x), tz - pos.z));
		double dev = MathHelper.wrapDegrees(toTarget - trackBearing);
		double bearing = trackBearing + MathHelper.clamp(dev, -MAX_DEVIATION, MAX_DEVIATION);

		double desired = bearing;
		if (hv * 20.0 > 2.0) {
			double velBearing = Math.toDegrees(Math.atan2(-vel.x, vel.z));
			double e = MathHelper.wrapDegrees(bearing - velBearing);
			desired = bearing + MathHelper.clamp(DRIFT_GAIN * e, -45.0, 45.0);
		}

		float yaw = boat.getYaw();
		double err = MathHelper.wrapDegrees(desired - yaw);

		// Aktualna prędkość obrotu łódki (stopnie/tick).
		double yawRate = haveLastYaw ? MathHelper.wrapDegrees(yaw - lastYaw) : 0.0;
		lastYaw = yaw;
		haveLastYaw = true;

		// Na lodzie obrót wygasa bardzo wolno (tłumienie = poślizg bloku pod łódką).
		BlockPos below = BlockPos.ofFloored(pos.x, pos.y - 0.5, pos.z);
		double decay = world.getBlockState(below).getBlock().getSlipperiness();

		// Każde wciśnięcie A/D zmienia prędkość obrotu o 1 stopień/tick.
		double wantedRate = MathHelper.clamp(err * cfg.sensitivity, -MAX_YAW_RATE, MAX_YAW_RATE);
		double delta = wantedRate - yawRate * decay;
		boolean pressLeft = delta < -0.5;
		boolean pressRight = delta > 0.5;

		// Gazu nie dajemy, gdy dziób jest odwrócony (po zderzeniu) - najpierw się obracamy.
		boolean forward = fwdSpeed < cfg.speed && Math.abs(err) < 100.0;

		boat.setInputs(pressLeft, pressRight, forward, false);
	}

	private static boolean isTrack(ClientWorld world, double x, double z, int y) {
		int bx = MathHelper.floor(x);
		int bz = MathHelper.floor(z);
		// Do 3 bloków w dół - tolerancja na lekkie podbicie łódki po zderzeniu.
		return isIce(world, bx, y - 1, bz) || isIce(world, bx, y - 2, bz) || isIce(world, bx, y - 3, bz);
	}

	private static boolean isIce(ClientWorld world, int x, int y, int z) {
		Block b = world.getBlockState(new BlockPos(x, y, z)).getBlock();
		return b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE || b == Blocks.FROSTED_ICE;
	}

	/** Odległość od (px,pz) w kierunku (sx,sz) do pierwszego bloku, który nie jest lodem. */
	private static double scan(ClientWorld world, double px, double pz, double sx, double sz, int y, double max) {
		for (double d = 0.5; d <= max; d += 0.5) {
			if (!isTrack(world, px + sx * d, pz + sz * d, y)) {
				return d - 0.5;
			}
		}
		return max;
	}
}
