/*
 * Copyright (c) 2014-2026 Wurst-Imperium and contributors.
 *
 * This source code is subject to the terms of the GNU General
 * Public License, version 3.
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
	private static final int STUCK_TICKS = 40;
	private static final int SEEK_DELAY = 60;
	
	private final EnumSetting<Mode> mode = new EnumSetting<>("Mode",
		"\u00a7lPatrol\u00a7r: sweep the field lane by lane (zigzag), break"
			+ " pumpkins around, and walk to far pumpkins when nothing is"
			+ " nearby.\n"
			+ "\u00a7lPathfind\u00a7r: always walk to the nearest pumpkin.",
		Mode.values(), Mode.PATROL);
	
	private final SliderSetting searchRange = new SliderSetting("Search range",
		"How far to search for pumpkins.", 48, 4, 96, 1, ValueDisplay.INTEGER);
	
	private final SliderSetting detectRange = new SliderSetting("Detect range",
		"Patrol mode: how many blocks ahead to check for non-pumpkin"
			+ " blocks before turning around.",
		2, 1, 6, 1, ValueDisplay.INTEGER);
	
	private final SliderSetting laneWidth = new SliderSetting("Lane width",
		"Patrol mode: how many blocks to move sideways at the end of"
			+ " each lane.",
		6, 1, 16, 1, ValueDisplay.INTEGER);
	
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
	
	// Pathfinding (Pathfind mode + Patrol seek)
	private BlockPos target;
	private PumpkinPathFinder pathFinder;
	private PathProcessor processor;
	private long targetWaitStartTime;
	private int searchTimer;
	private int repathCount;
	
	// Patrol mode
	private PatrolState patrolState = PatrolState.WALK;
	private Direction patrolDir;
	private Direction sideDir;
	private Direction nextDir;
	private Vec3 shiftStart;
	private int reverseCooldown;
	private int stuckTicks;
	private int idleTicks;
	private Vec3 lastPos;
	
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
		addSetting(laneWidth);
		addSetting(searchRange);
	}
	
	@Override
	protected void onEnable()
	{
		ignoredTargets.clear();
		searchTimer = 0;
		resetPatrol();
		EVENTS.add(UpdateListener.class, this);
	}
	
	@Override
	protected void onDisable()
	{
		EVENTS.remove(UpdateListener.class, this);
		stopBreaking();
		resetPath();
		resetPatrol();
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
			clearPath();
			searchTimer = 0;
		}
		
		if(autoBreak.isChecked())
			breakNearbyPumpkin();
		else
			stopBreaking();
		
		if(!autoWalk.isChecked())
		{
			resetPath();
			resetPatrol();
			return;
		}
		
		if(mode.getSelected() == Mode.PATROL)
			patrol();
		else
		{
			if(patrolDir != null)
				resetPatrol();
			pathfind();
		}
	}
	
	// ---------- Patrol mode ----------
	
	private void patrol()
	{
		if(patrolDir == null)
		{
			patrolDir = MC.player.getDirection();
			sideDir = patrolDir.getClockWise();
			patrolState = PatrolState.WALK;
		}
		
		if(reverseCooldown > 0)
			reverseCooldown--;
		
		switch(patrolState)
		{
			case WALK -> patrolWalk();
			case SHIFT -> patrolShift();
			case SEEK -> patrolSeek();
		}
	}
	
	// Walk along the current lane.
	private void patrolWalk()
	{
		// Nothing broken for a while -> go to the nearest far pumpkin.
		if(currentBreak != null)
			idleTicks = 0;
		else if(++idleTicks >= SEEK_DELAY)
		{
			idleTicks = 0;
			target = findNearestPumpkin();
			if(target != null)
			{
				releaseControls();
				patrolState = PatrolState.SEEK;
				return;
			}
		}
		
		// End of lane -> shift sideways, then turn around.
		if(reverseCooldown == 0
			&& (isObstacleAhead(patrolDir) || stuckTicks >= STUCK_TICKS))
		{
			nextDir = patrolDir.getOpposite();
			shiftStart = MC.player.position();
			patrolState = PatrolState.SHIFT;
			stuckTicks = 0;
			lastPos = null;
			return;
		}
		
		walk(patrolDir);
	}
	
	// Move sideways to the next lane.
	private void patrolShift()
	{
		Vec3 pos = MC.player.position();
		double moved = (pos.x - shiftStart.x) * sideDir.getStepX()
			+ (pos.z - shiftStart.z) * sideDir.getStepZ();
		
		// Edge of the field -> sweep back the other way next time.
		if(isObstacleAhead(sideDir) || stuckTicks >= STUCK_TICKS)
		{
			sideDir = sideDir.getOpposite();
			finishShift();
			return;
		}
		
		if(moved >= laneWidth.getValue())
		{
			finishShift();
			return;
		}
		
		walk(sideDir);
	}
	
	private void finishShift()
	{
		patrolDir = nextDir;
		patrolState = PatrolState.WALK;
		reverseCooldown = REVERSE_COOLDOWN;
		stuckTicks = 0;
		lastPos = null;
	}
	
	// Pathfind to a far pumpkin, then go back to patrolling.
	private void patrolSeek()
	{
		if(target == null)
		{
			releaseControls();
			patrolState = PatrolState.WALK;
			idleTicks = 0;
			stuckTicks = 0;
			lastPos = null;
			return;
		}
		
		pathfind();
	}
	
	private void walk(Direction dir)
	{
		MC.player.setYRot(dir.toYRot());
		MC.options.keyUp.setDown(true);
		controlsLocked = true;
		
		Vec3 pos = MC.player.position();
		if(lastPos != null && pos.distanceToSqr(lastPos) < 1e-4)
			stuckTicks++;
		else
			stuckTicks = 0;
		lastPos = pos;
	}
	
	private boolean isObstacleAhead(Direction dir)
	{
		BlockPos feet = BlockPos.containing(MC.player.position());
		int range = detectRange.getValueI();
		
		for(int i = 1; i <= range; i++)
		{
			BlockPos pos = feet.relative(dir, i);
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
	
	private void resetPatrol()
	{
		patrolState = PatrolState.WALK;
		patrolDir = null;
		sideDir = null;
		nextDir = null;
		shiftStart = null;
		reverseCooldown = 0;
		stuckTicks = 0;
		idleTicks = 0;
		lastPos = null;
	}
	
	// ---------- Pathfinding ----------
	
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
	
	private enum PatrolState
	{
		WALK,
		SHIFT,
		SEEK;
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
