
package net.wurstclient.hacks;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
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
	
	private final SliderSetting searchRange = new SliderSetting("Search range",
		"How far to search for pumpkins.", 48, 4, 96, 1, ValueDisplay.INTEGER);
	
	private final CheckboxSetting autoWalk = new CheckboxSetting("Auto walk",
		"Automatically walk to the nearest pumpkin.", true);
	
	private final CheckboxSetting autoBreak = new CheckboxSetting("Auto break",
		"Break pumpkins in reach without turning the camera.", true);
	
	private final SliderSetting breakRange = new SliderSetting("Break range",
		4.5, 1, 6, 0.05, ValueDisplay.DECIMAL);
	
	private final CheckboxSetting avoidFences = new CheckboxSetting(
		"Avoid fences",
		"Only break from a side that is not blocked by fences, walls or"
			+ " other blocks. Walks around to another side if needed.",
		true);
	
	private final Set<BlockPos> ignoredTargets = new HashSet<>();
	
	private BlockPos target;
	private PumpkinPathFinder pathFinder;
	private PathProcessor processor;
	
	private BlockPos currentBreak;
	private long targetWaitStartTime;
	private int searchTimer;
	private int repathCount;
	private boolean controlsLocked;
	
	public PumpkinBotHack()
	{
		super("PumpkinBot");
		setCategory(Category.BLOCKS);
		addSetting(searchRange);
		addSetting(autoWalk);
		addSetting(autoBreak);
		addSetting(breakRange);
		addSetting(avoidFences);
	}
	
	@Override
	protected void onEnable()
	{
		ignoredTargets.clear();
		searchTimer = 0;
		EVENTS.add(UpdateListener.class, this);
	}
	
	@Override
	protected void onDisable()
	{
		EVENTS.remove(UpdateListener.class, this);
		stopBreaking();
		resetPath();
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
			if(target != null || controlsLocked)
				resetPath();
			return;
		}
		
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
				return;
			}
		}
		
		// Breakable from here (in reach AND not blocked by a fence).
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
		
		// Blocked by a fence or out of reach -> walk to another side.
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
	
	/**
	 * Returns the closest face of the block that faces the eyes, is in
	 * range and (if enabled) is not hidden behind a fence/other block.
	 */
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
			
			// Face must point toward the player.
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
	
	// False if a fence (or any other collidable block) is in the way.
	private boolean hasClearPath(Vec3 from, Vec3 to, BlockPos pos)
	{
		BlockHitResult result = MC.level.clip(new ClipContext(from, to,
			ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, MC.player));
		
		return result.getType() == HitResult.Type.MISS
			|| result.getBlockPos().equals(pos);
	}
	
	// ---------- Searching / pathing ----------
	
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
	
	private void resetPath()
	{
		releaseControls();
		target = null;
		pathFinder = null;
		processor = null;
		targetWaitStartTime = 0;
		repathCount = 0;
	}
	
	private class PumpkinPathFinder extends PathFinder
	{
		private final BlockPos pumpkin;
		
		public PumpkinPathFinder(BlockPos pumpkin)
		{
			super(pumpkin);
			this.pumpkin = pumpkin;
		}
		
		// Done at a spot where a face is in reach and not behind a fence.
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
