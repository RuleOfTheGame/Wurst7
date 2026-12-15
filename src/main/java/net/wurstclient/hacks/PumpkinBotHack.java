/*
 * Copyright (c) 2014-$YEAR Wurst-Imperium and contributors.
 *
 * This source code is subject to the terms of the GNU General Public
 * License, version 3. If a copy of the GPL was not distributed with this
 * file, You can obtain one at: https://www.gnu.org/licenses/gpl-3.0.txt
 */

package net.wurstclient.hacks;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import net.wurstclient.Category;
import net.wurstclient.SearchTags;
import net.wurstclient.ai.PathFinder;
import net.wurstclient.ai.PathProcessor;
import net.wurstclient.events.UpdateListener;
import net.wurstclient.hack.Hack;
import net.wurstclient.settings.CheckboxSetting;
import net.wurstclient.settings.EnumSetting;
import net.wurstclient.settings.SliderSetting;
import net.wurstclient.settings.SliderSetting.ValueDisplay;
import net.wurstclient.util.BlockUtils;
import net.wurstclient.util.RotationUtils;

@SearchTags({"pumpkin bot", "pumpkin finder"})
public final class PumpkinBotHack extends Hack implements UpdateListener
{
	private static final long TARGET_TIMEOUT = 5000;
	private static final int SEARCH_COOLDOWN = 20;
	private static final int MAX_VERTICAL_RANGE = 8;
	private static final int MAX_REPATHS = 3;
	private static final double EYE_HEIGHT = 1.62;
	
	private static final int REVERSE_COOLDOWN = 20;
	private static final int STUCK_TICKS = 30;
	private static final int PATROL_PROGRESS_INTERVAL = 10;
	private static final double MIN_PATROL_PROGRESS_SQ = 0.0225;
	
	private final EnumSetting<Mode> mode = new EnumSetting<>("Mode",
		"\u00a7lPatrol\u00a7r: walk straight, break pumpkins around, turn"
			+ " around when a non-pumpkin block is ahead.\n"
			+ "\u00a7lPathfind\u00a7r: walk to the nearest pumpkin.",
		Mode.values(), Mode.PATROL);
	
	private final SliderSetting searchRange = new SliderSetting("Search range",
		"Pathfind mode: how far to search for pumpkins.", 48, 4, 96, 1,
		ValueDisplay.INTEGER);
	
	private final SliderSetting detectRange = new SliderSetting("Detect range",
		"Patrol mode: how many blocks ahead to check for non-pumpkin"
			+ " blocks before turning around.",
		2, 1, 6, 1, ValueDisplay.INTEGER);
	
	private final CheckboxSetting autoWalk =
		new CheckboxSetting("Auto walk", true);
	
	private final CheckboxSetting autoBreak = new CheckboxSetting("Auto break",
		"Break pumpkins in reach without turning the camera.", true);
	
	private final SliderSetting breakRange = new SliderSetting("Break range",
		4.5, 1, 6, 0.05, ValueDisplay.DECIMAL);
	
	private final CheckboxSetting avoidFences = new CheckboxSetting(
		"Avoid fences",
		"Only break from a side that is not blocked by fences, walls or"
			+ " other blocks.",
		true);
	
	private final Set<BlockPos> ignoredTargets = new HashSet<>();
	
	// Pathfind mode
	private BlockPos target;
	private PumpkinPathFinder pathFinder;
	private PathProcessor processor;
	private long targetWaitStartTime;
	private int searchTimer;
	private int repathCount;
	
	// Patrol mode
	private Direction patrolDir;
	private int reverseCooldown;
	private int stuckTicks;
	private int patrolProgressTicks;
	private Vec3 patrolCheckpoint;
	
	private BlockPos currentBreak;
	private boolean controlsLocked;
	
	public PumpkinBotHack()
	{
		super("PumpkinBot");
		setCategory(Category.BLOCKS);
		addSetting(mode);
		addSetting(autoWalk);
		addSetting(autoBreak);
		addSetting(breakRange);
		addSetting(avoidFences);
		addSetting(detectRange);
		addSetting(searchRange);
	}
	
	@Override
	protected void onEnable()
	{
		ignoredTargets.clear();
		searchTimer = 0;
		patrolDir = null;
		reverseCooldown = 0;
		stuckTicks = 0;
		patrolProgressTicks = 0;
		patrolCheckpoint = null;
		EVENTS.add(UpdateListener.class, this);
	}
	
	@Override
	protected void onDisable()
	{
		EVENTS.remove(UpdateListener.class, this);
		stopBreaking();
		resetPath();
		patrolDir = null;
		ignoredTargets.clear();
	}
	
	@Override
	public void onUpdate()
	{
		if(MC.player == null || MC.level == null || MC.gameMode == null)
			return;
		
		ignoredTargets.removeIf(pos -> !isPumpkin(pos));
		
		if(target != null && !isPumpkin(target))
		{
			resetPath();
			searchTimer = 0;
		}
		
		if(autoBreak.isChecked())
			breakNearbyPumpkin();
		else
			stopBreaking();
		
		if(!autoWalk.isChecked())
		{
			resetPath();
			patrolDir = null;
			return;
		}
		
		if(mode.getSelected() == Mode.PATROL)
		{
			patrolWithTargetSearch();
		}else
		{
			patrolDir = null;
			pathfind();
		}
	}
	
	// ---------- Patrol mode ----------

	// Patrol continuously, but temporarily leave the patrol route to reach
	// pumpkins found anywhere inside Search range.
	private void patrolWithTargetSearch()
	{
		if(target == null)
		{
			if(searchTimer > 0)
			{
				searchTimer--;
				patrol();
				return;
			}

			target = findNearestPumpkin();
			if(target == null)
			{
				searchTimer = SEARCH_COOLDOWN;
				patrol();
				return;
			}
		}

		// Keep the target and let the existing pathfinder navigate to it.
		// Once it is mined, onUpdate() clears it and the next scan finds another.
		patrolDir = null;
		pathfind();
	}

	private void patrol()
	{
		if(patrolDir == null)
			patrolDir = MC.player.getDirection();
		
		if(reverseCooldown > 0)
			reverseCooldown--;

		// Measure actual horizontal progress over a short interval. This also
		// detects being pushed against fences where the player position jitters
		// slightly instead of staying perfectly still.
		Vec3 pos = MC.player.position();
		if(patrolCheckpoint == null)
		{
			patrolCheckpoint = pos;
			patrolProgressTicks = 0;
		}

		patrolProgressTicks++;
		if(patrolProgressTicks >= PATROL_PROGRESS_INTERVAL)
		{
			double dx = pos.x - patrolCheckpoint.x;
			double dz = pos.z - patrolCheckpoint.z;
			double horizontalProgressSq = dx * dx + dz * dz;

			if(horizontalProgressSq < MIN_PATROL_PROGRESS_SQ)
				stuckTicks += PATROL_PROGRESS_INTERVAL;
			else
				stuckTicks = 0;

			patrolCheckpoint = pos;
			patrolProgressTicks = 0;
		}

		// Obstacle ahead or no meaningful progress -> turn around.
		if(reverseCooldown == 0
			&& (isObstacleAhead() || stuckTicks >= STUCK_TICKS))
		{
			patrolDir = patrolDir.getOpposite();
			reverseCooldown = REVERSE_COOLDOWN;
			stuckTicks = 0;
			patrolProgressTicks = 0;
			patrolCheckpoint = pos;
		}

		// Keep walking while breaking pumpkins around.
		MC.player.setYRot(patrolDir.toYRot());
		MC.options.keyUp.setDown(true);
		controlsLocked = true;
	}
	
	private boolean isObstacleAhead()
	{
		BlockPos feet = BlockPos.containing(MC.player.position());
		int range = detectRange.getValueI();
		
		for(int i = 1; i <= range; i++)
		{
			BlockPos pos = feet.relative(patrolDir, i);
			if(isObstacle(pos) || isObstacle(pos.above()))
				return true;
		}
		
		return false;
	}
	
	// Solid, non-pumpkin block (fence, wall, stone...). Stems, grass,
	// flowers and air are not obstacles.
	private boolean isObstacle(BlockPos pos)
	{
		if(isPumpkin(pos))
			return false;
		
		BlockState state = MC.level.getBlockState(pos);
		return !state.getCollisionShape(MC.level, pos).isEmpty();
	}
	
	// ---------- Pathfind mode ----------
	
	private void pathfind()
	{
		if(target == null)
		{
			if(searchTimer > 0)
			{
				searchTimer--;
				return;
			}
			
			target = findNearestPumpkin();
			if(target == null)
			{
				searchTimer = SEARCH_COOLDOWN;
				releaseControls();
				return;
			}
		}
		
		if(canBreakFromHere(target))
		{
			releaseControls();
			pathFinder = null;
			processor = null;
			
			if(targetWaitStartTime == 0)
				targetWaitStartTime = System.currentTimeMillis();
			
			if(System.currentTimeMillis() - targetWaitStartTime >= TARGET_TIMEOUT)
				ignoreTarget();
			
			return;
		}
		
		targetWaitStartTime = 0;
		
		if(pathFinder == null)
		{
			if(repathCount++ >= MAX_REPATHS)
			{
				ignoreTarget();
				return;
			}
			
			pathFinder = new PumpkinPathFinder(target);
			processor = null;
		}
		
		if(!pathFinder.isDone() && !pathFinder.isFailed())
		{
			lockControls();
			pathFinder.think();
			return;
		}
		
		if(pathFinder.isFailed())
		{
			ignoreTarget();
			return;
		}
		
		if(processor == null)
		{
			pathFinder.formatPath();
			processor = pathFinder.getProcessor();
			if(processor == null)
			{
				ignoreTarget();
				return;
			}
		}
		
		if(!pathFinder.isPathStillValid(processor.getIndex())
			|| processor.getTicksOffPath() > 20)
		{
			pathFinder = null;
			return;
		}
		
		lockControls();
		processor.process();
		
		if(processor.isDone())
		{
			releaseControls();
			pathFinder = null;
			processor = null;
		}
	}
	
	// ---------- Breaking ----------
	
	private record BreakFace(Vec3 hitVec, Direction side)
	{}
	
	private void breakNearbyPumpkin()
	{
		Vec3 eyes = RotationUtils.getEyesPos();
		double range = breakRange.getValue();
		
		BlockPos pos = null;
		BreakFace face = null;
		
		if(target != null)
		{
			face = getClearFace(eyes, target, range);
			if(face != null)
				pos = target;
		}
		
		if(pos == null)
		{
			BlockPos playerPos = BlockPos.containing(MC.player.position());
			int r = (int)Math.ceil(range) + 1;
			
			pos = BlockUtils
				.getAllInBoxStream(playerPos.offset(-r, -r, -r),
					playerPos.offset(r, r, r))
				.filter(this::isPumpkin)
				.filter(p -> !ignoredTargets.contains(p))
				.filter(p -> getClearFace(eyes, p, range) != null)
				.min(Comparator.comparingDouble(p -> p.distToCenterSqr(eyes)))
				.map(BlockPos::immutable).orElse(null);
			
			if(pos != null)
				face = getClearFace(eyes, pos, range);
		}
		
		if(pos == null || face == null)
		{
			stopBreaking();
			return;
		}
		
		if(currentBreak != null && !currentBreak.equals(pos))
			MC.gameMode.stopDestroyBlock();
		
		currentBreak = pos;
		
		// Server-side rotation only, camera stays still.
		WURST.getRotationFaker().faceVectorPacket(face.hitVec());
		
		if(MC.gameMode.continueDestroyBlock(pos, face.side()))
			MC.player.swing(InteractionHand.MAIN_HAND);
	}
	
	private void stopBreaking()
	{
		if(currentBreak == null)
			return;
		
		MC.gameMode.stopDestroyBlock();
		currentBreak = null;
	}
	
	private boolean canBreakFromHere(BlockPos pos)
	{
		return getClearFace(RotationUtils.getEyesPos(), pos,
			breakRange.getValue()) != null;
	}
	
	private BreakFace getClearFace(Vec3 eyes, BlockPos pos, double range)
	{
		Vec3 center = Vec3.atCenterOf(pos);
		double rangeSq = range * range;
		
		BreakFace best = null;
		double bestDist = Double.MAX_VALUE;
		
		for(Direction dir : Direction.values())
		{
			Vec3 hit = center.add(dir.getStepX() * 0.5, dir.getStepY() * 0.5,
				dir.getStepZ() * 0.5);
			
			Vec3 toEyes = eyes.subtract(hit);
			if(toEyes.x * dir.getStepX() + toEyes.y * dir.getStepY()
				+ toEyes.z * dir.getStepZ() <= 0)
				continue;
			
			double dist = eyes.distanceToSqr(hit);
			if(dist > rangeSq || dist >= bestDist)
				continue;
			
			if(avoidFences.isChecked() && !hasClearPath(eyes, hit, pos))
				continue;
			
			best = new BreakFace(hit, dir);
			bestDist = dist;
		}
		
		return best;
	}
	
	private boolean hasClearPath(Vec3 from, Vec3 to, BlockPos pos)
	{
		BlockHitResult result = MC.level.clip(new ClipContext(from, to,
			ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, MC.player));
		
		return result.getType() == HitResult.Type.MISS
			|| result.getBlockPos().equals(pos);
	}
	
	// ---------- Helpers ----------
	
	private BlockPos findNearestPumpkin()
	{
		BlockPos playerPos = BlockPos.containing(MC.player.position());
		Vec3 pos = MC.player.position();
		int range = searchRange.getValueI();
		int vRange = Math.min(range, MAX_VERTICAL_RANGE);
		
		return BlockUtils
			.getAllInBoxStream(playerPos.offset(-range, -vRange, -range),
				playerPos.offset(range, vRange, range))
			.filter(this::isPumpkin).filter(p -> !ignoredTargets.contains(p))
			.min(Comparator.comparingDouble(p -> p.distToCenterSqr(pos)))
			.map(BlockPos::immutable).orElse(null);
	}
	
	private boolean isPumpkin(BlockPos pos)
	{
		var block = BlockUtils.getBlock(pos);
		return block == Blocks.PUMPKIN || block == Blocks.CARVED_PUMPKIN
			|| block == Blocks.JACK_O_LANTERN;
	}
	
	private void ignoreTarget()
	{
		if(target != null)
			ignoredTargets.add(target);
		resetPath();
	}
	
	private void lockControls()
	{
		PathProcessor.lockControls();
		controlsLocked = true;
	}
	
	private void releaseControls()
	{
		if(!controlsLocked)
			return;
		PathProcessor.releaseControls();
		controlsLocked = false;
	}
	
	// Clears pathfinding state without touching controls.
	private void clearPath()
	{
		target = null;
		pathFinder = null;
		processor = null;
		targetWaitStartTime = 0;
		repathCount = 0;
	}
	
	private void resetPath()
	{
		releaseControls();
		clearPath();
	}
	
	private enum Mode
	{
		PATROL("Patrol"),
		PATHFIND("Pathfind");
		
		private final String name;
		
		private Mode(String name)
		{
			this.name = name;
		}
		
		@Override
		public String toString()
		{
			return name;
		}
	}
	
	private class PumpkinPathFinder extends PathFinder
	{
		private final BlockPos pumpkin;
		
		public PumpkinPathFinder(BlockPos pumpkin)
		{
			super(pumpkin);
			this.pumpkin = pumpkin;
		}
		
		@Override
		protected boolean checkDone()
		{
			Vec3 eyes = Vec3.atBottomCenterOf(current).add(0, EYE_HEIGHT, 0);
			double range = breakRange.getValue() - 0.5;
			
			if(eyes.distanceToSqr(Vec3.atCenterOf(pumpkin)) > (range + 1)
				* (range + 1))
				return done = false;
			
			return done = getClearFace(eyes, pumpkin, range) != null;
		}
	}
}
