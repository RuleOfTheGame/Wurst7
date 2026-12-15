
package net.wurstclient.hacks;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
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
import net.wurstclient.util.BlockBreaker;
import net.wurstclient.util.BlockUtils;
import net.wurstclient.util.RotationUtils;

@SearchTags({"pumpkin bot", "pumpkin finder"})
public final class PumpkinBotHack extends Hack implements UpdateListener
{
	private static final long TARGET_TIMEOUT = 5000;
	private static final int SEARCH_COOLDOWN = 20;
	private static final int MAX_VERTICAL_RANGE = 8;
	
	private final SliderSetting searchRange = new SliderSetting("Search range",
		"How far to search for pumpkins.", 48, 4, 96, 1, ValueDisplay.INTEGER);
	
	private final CheckboxSetting autoWalk = new CheckboxSetting("Auto walk",
		"Automatically walk to the nearest pumpkin.", true);
	
	private final CheckboxSetting autoBreak = new CheckboxSetting("Auto break",
		"Break pumpkins in reach without turning the camera.", true);
	
	private final SliderSetting breakRange = new SliderSetting("Break range",
		4.5, 1, 6, 0.05, ValueDisplay.DECIMAL);
	
	private final Set<BlockPos> ignoredTargets = new HashSet<>();
	
	private BlockPos target;
	private PumpkinPathFinder pathFinder;
	private PathProcessor processor;
	
	private BlockPos currentBreak;
	private long targetWaitStartTime;
	private int searchTimer;
	private boolean controlsLocked;
	
	public PumpkinBotHack()
	{
		super("PumpkinBot");
		setCategory(Category.BLOCKS);
		addSetting(searchRange);
		addSetting(autoWalk);
		addSetting(autoBreak);
		addSetting(breakRange);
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
		
		// Target is gone -> search again right away.
		if(target != null && !isPumpkin(target))
		{
			resetPath();
			searchTimer = 0;
		}
		
		// Silently break pumpkins in reach (no camera rotation).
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
		
		// Find a target, throttled.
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
		
		// Target in reach: stop walking and wait for it to break.
		if(isInReach(target))
		{
			releaseControls();
			pathFinder = null;
			processor = null;
			
			if(targetWaitStartTime == 0)
				targetWaitStartTime = System.currentTimeMillis();
			
			// Can't break it (protected area, etc.) -> skip it.
			if(System.currentTimeMillis() - targetWaitStartTime >= TARGET_TIMEOUT)
				ignoreTarget();
			
			return;
		}
		
		targetWaitStartTime = 0;
		
		if(pathFinder == null)
		{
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
	
	private void breakNearbyPumpkin()
	{
		BlockPos pos;
		
		if(target != null && isInReach(target))
			pos = target;
		else
		{
			BlockPos playerPos = BlockPos.containing(MC.player.position());
			int r = (int)Math.ceil(breakRange.getValue()) + 1;
			Vec3 eyes = RotationUtils.getEyesPos();
			
			pos = BlockUtils
				.getAllInBoxStream(playerPos.offset(-r, -r, -r),
					playerPos.offset(r, r, r))
				.filter(this::isPumpkin)
				.filter(p -> !ignoredTargets.contains(p))
				.filter(this::isInReach)
				.min(Comparator.comparingDouble(p -> p.distToCenterSqr(eyes)))
				.map(BlockPos::immutable).orElse(null);
		}
		
		if(pos == null)
		{
			stopBreaking();
			return;
		}
		
		// Switching block -> cancel old progress.
		if(currentBreak != null && !currentBreak.equals(pos))
			MC.gameMode.stopDestroyBlock();
		
		currentBreak = pos;
		
		// Rotation is sent to the server only; camera does not move.
		BlockBreaker.breakOneBlock(pos);
	}
	
	private void stopBreaking()
	{
		if(currentBreak == null)
			return;
		
		MC.gameMode.stopDestroyBlock();
		currentBreak = null;
	}
	
	private boolean isInReach(BlockPos pos)
	{
		double range = breakRange.getValue();
		return RotationUtils.getEyesPos()
			.distanceToSqr(Vec3.atCenterOf(pos)) <= range * range;
	}
	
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
	}
	
	private class PumpkinPathFinder extends PathFinder
	{
		private final BlockPos pumpkin;
		
		public PumpkinPathFinder(BlockPos pumpkin)
		{
			super(pumpkin);
			this.pumpkin = pumpkin;
		}
		
		// Done once the pumpkin is within break range from this node.
		@Override
		protected boolean checkDone()
		{
			double range = breakRange.getValue() - 0.5;
			Vec3 eyes = Vec3.atBottomCenterOf(current).add(0, 1.62, 0);
			return done =
				eyes.distanceToSqr(Vec3.atCenterOf(pumpkin)) <= range * range;
		}
	}
}
