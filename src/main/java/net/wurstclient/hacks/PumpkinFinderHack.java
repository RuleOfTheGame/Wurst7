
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

@SearchTags({"pumpkin finder", "pumpkin navigator"})
public final class PumpkinFinderHack extends Hack
    implements UpdateListener
{
    private static final int MAX_VERTICAL_RANGE = 8;
    private static final int SEARCH_COOLDOWN = 20;
    private static final int MAX_REPATHS = 3;

    private final SliderSetting searchRange = new SliderSetting(
        "Search range",
        "How far to search for pumpkins.",
        48, 4, 96, 1, ValueDisplay.INTEGER);

    private final CheckboxSetting normalPumpkin =
        new CheckboxSetting(
            "Pumpkin",
            "Find normal pumpkins.",
            true);

    private final CheckboxSetting carvedPumpkin =
        new CheckboxSetting(
            "Carved Pumpkin",
            "Find carved pumpkins.",
            true);

    private final CheckboxSetting jackOLantern =
        new CheckboxSetting(
            "Jack o'Lantern",
            "Find jack o'lanterns.",
            true);

    private final Set<BlockPos> ignoredTargets = new HashSet<>();

    private BlockPos target;
    private PumpkinPathFinder pathFinder;
    private PathProcessor processor;

    private int searchTimer;
    private int repathCount;

    private boolean controlsLocked;
    private boolean reachedTarget;

    public PumpkinFinderHack()
    {
        super("PumpkinFinder");

        setCategory(Category.BLOCKS);

        addSetting(searchRange);
        addSetting(normalPumpkin);
        addSetting(carvedPumpkin);
        addSetting(jackOLantern);
    }

    @Override
    protected void onEnable()
    {
        ignoredTargets.clear();

        searchTimer = 0;
        repathCount = 0;
        reachedTarget = false;

        resetPath();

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

        // Remove ignored positions when their pumpkins disappear.
        ignoredTargets.removeIf(pos -> !isSelectedPumpkin(pos));

        // Target disappeared or was deselected.
        if(target != null && !isSelectedPumpkin(target))
        {
            resetPath();
            searchTimer = 0;
        }

        // Wait until the current target is removed.
        if(reachedTarget)
        {
            releaseControls();
            return;
        }

        // Search for a new target.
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

            repathCount = 0;
            pathFinder = new PumpkinPathFinder(target);
        }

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

        // Calculate path.
        if(!pathFinder.isDone() && !pathFinder.isFailed())
        {
            lockControls();
            pathFinder.think();
            return;
        }

        // No available path.
        if(pathFinder.isFailed())
        {
            ignoreTarget();
            return;
        }

        // Already next to the pumpkin.
        if(pathFinder.isDone())
        {
            reachedTarget = true;
            releaseControls();
            return;
        }

        // Create movement processor.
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

        // Check whether the path is still valid.
        if(!pathFinder.isPathStillValid(processor.getIndex())
            || processor.getTicksOffPath() > 20)
        {
            pathFinder = null;
            processor = null;
            return;
        }

        // Move toward the pumpkin.
        lockControls();
        processor.process();

        if(processor.isDone())
        {
            releaseControls();

            reachedTarget = true;

            pathFinder = null;
            processor = null;
        }
    }

    // Find the nearest selected pumpkin in all directions.
    private BlockPos findNearestPumpkin()
    {
        BlockPos playerPos =
            BlockPos.containing(MC.player.position());

        int range = searchRange.getValueI();
        int verticalRange = Math.min(range, MAX_VERTICAL_RANGE);

        return BlockUtils.getAllInBoxStream(
            playerPos.offset(-range, -verticalRange, -range),
            playerPos.offset(range, verticalRange, range))
            .filter(this::isSelectedPumpkin)
            .filter(pos -> !ignoredTargets.contains(pos))
            .min(Comparator.comparingDouble(
                pos -> pos.distToCenterSqr(
                    MC.player.position())))
            .map(BlockPos::immutable)
            .orElse(null);
    }

    // Check whether a block is selected.
    private boolean isSelectedPumpkin(BlockPos pos)
    {
        var block = BlockUtils.getBlock(pos);

        return (block == Blocks.PUMPKIN
                && normalPumpkin.isChecked())
            || (block == Blocks.CARVED_PUMPKIN
                && carvedPumpkin.isChecked())
            || (block == Blocks.JACK_O_LANTERN
                && jackOLantern.isChecked());
    }

    // Check whether the player is next to the target.
    private boolean isNextToTarget(
        BlockPos pos, BlockPos pumpkin)
    {
        return pos.north().equals(pumpkin)
            || pos.east().equals(pumpkin)
            || pos.south().equals(pumpkin)
            || pos.west().equals(pumpkin)
            || pos.above().equals(pumpkin)
            || pos.below().equals(pumpkin);
    }

    private void ignoreTarget()
    {
        if(target != null)
            ignoredTargets.add(target);

        resetPath();
    }

    private void lockControls()
    {
        if(controlsLocked)
            return;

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

        repathCount = 0;
        reachedTarget = false;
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
            return done = isNextToTarget(current, pumpkin);
        }
    }
}
