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
import net.wurstclient.util.BlockUtils;

@SearchTags({"melon bot", "melon finder", "watermelon"})
public final class MelonBotHack extends Hack implements UpdateListener
{
	private static final long TARGET_TIMEOUT = 3000;
	private static final int SEARCH_COOLDOWN = 20;
	private static final int MAX_VERTICAL_RANGE = 8;
	
	private final SliderSetting searchRange = new SliderSetting("Search range",
		"How far to search for melons.", 48, 4, 96, 1, ValueDisplay.INTEGER);
	
	private final CheckboxSetting autoWalk = new CheckboxSetting("Auto walk",
		"Automatically walk to the nearest melon.", true);
	
	private final Set<BlockPos> ignoredTargets = new HashSet<>();
	
	private BlockPos target;
	private MelonPathFinder pathFinder;
	private PathProcessor processor;
	
	private long targetWaitStartTime;
	private int searchTimer;
	private boolean controlsLocked;
	
	public MelonBotHack()
	{
		super("MelonBot");
		setCategory(Category.BLOCKS);
		addSetting(searchRange);
		addSetting(autoWalk);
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
		resetPath();
		ignoredTargets.clear();
	}
	
	@Override
	public void onUpdate()
	{
		if(MC.player == null || MC.level == null)
			return;
		
		if(!autoWalk.isChecked())
		{
			if(target != null || controlsLocked)
				resetPath();
			return;
		}
		
		ignoredTargets.removeIf(pos -> !isMelon(pos));
		
		// Target broken (by another hack) -> search again right away.
		if(target != null && !isMelon(target))
		{
			resetPath();
			searchTimer = 0;
			return;
		}
		
		// Find a target, throttled to avoid scanning every tick.
		if(target == null)
		{
			if(searchTimer > 0)
			{
				searchTimer--;
				return;
			}
			
			target = findNearestMelon();
			if(target == null)
			{
				searchTimer = SEARCH_COOLDOWN;
				return;
			}
		}
		
		// Next to target: face it and wait for it to be broken.
		if(isNextToTarget(target))
		{
			releaseControls();
			pathFinder = null;
			processor = null;
			
			WURST.getRotationFaker().faceVectorClient(Vec3.atCenterOf(target));
			
			if(targetWaitStartTime == 0)
				targetWaitStartTime = System.currentTimeMillis();
			
			if(System.currentTimeMillis() - targetWaitStartTime >= TARGET_TIMEOUT)
				ignoreTarget();
			
			return;
		}
		
		targetWaitStartTime = 0;
		
		// (Re)create path finder whenever needed.
		if(pathFinder == null)
		{
			pathFinder = new MelonPathFinder(target);
			processor = null;
		}
		
		// Calculate path.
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
		
		// Path finished but not adjacent -> repath next tick.
		if(processor.isDone())
		{
			releaseControls();
			pathFinder = null;
			processor = null;
		}
	}
	
	private BlockPos findNearestMelon()
	{
		BlockPos playerPos = BlockPos.containing(MC.player.position());
		Vec3 playerVec = MC.player.position();
		int range = searchRange.getValueI();
		int vRange = Math.min(range, MAX_VERTICAL_RANGE);
		
		return BlockUtils
			.getAllInBoxStream(playerPos.offset(-range, -vRange, -range),
				playerPos.offset(range, vRange, range))
			.filter(this::isMelon).filter(pos -> !ignoredTargets.contains(pos))
			.min(Comparator.comparingDouble(pos -> pos.distToCenterSqr(playerVec)))
			.map(BlockPos::immutable).orElse(null);
	}
	
	private boolean isMelon(BlockPos pos)
	{
		return BlockUtils.getBlock(pos) == Blocks.MELON;
	}
	
	private boolean isNextToTarget(BlockPos melon)
	{
		return isAdjacent(BlockPos.containing(MC.player.position()), melon);
	}
	
	// Adjacent to feet or head block (horizontally), or directly below/above.
	private static boolean isAdjacent(BlockPos feet, BlockPos melon)
	{
		BlockPos head = feet.above();
		for(BlockPos p : new BlockPos[]{feet, head})
			if(p.north().equals(melon) || p.south().equals(melon)
				|| p.east().equals(melon) || p.west().equals(melon))
				return true;
		
		return feet.below().equals(melon) || head.above().equals(melon);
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
	
	private class MelonPathFinder extends PathFinder
	{
		private final BlockPos melon;
		
		public MelonPathFinder(BlockPos melon)
		{
			super(melon);
			this.melon = melon;
		}
		
		@Override
		protected boolean checkDone()
		{
			return done = isAdjacent(current, melon);
		}
	}
}
