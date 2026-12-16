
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

@SearchTags({"pumpkin finder", "pumpkin navigator"})
public final class PumpkinFinderHack extends Hack
    implements UpdateListener
{
    private static final long TARGET_TIMEOUT = 5000;
    private static final int SEARCH_COOLDOWN = 20;
    private static final int MAX_VERTICAL_RANGE = 8;
    private static final int MAX_REPATHS = 3;
    private static final double EYE_HEIGHT = 1.62;

    private final SliderSetting searchRange = new SliderSetting(
        "Search range",
        "How far to search for pumpkins.",
        48, 4, 96, 1, ValueDisplay.INTEGER);

    private final SliderSetting approachRange = new SliderSetting(
        "Approach range",
        "How close the player should get to the pumpkin.",
        4.5, 1, 6, 0.05, ValueDisplay.DECIMAL);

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

    private final CheckboxSetting avoidObstacles =
        new CheckboxSetting(
            "Avoid obstacles",
            "Only approach pumpkins with a clear path.",
            true);

    private final Set<BlockPos> ignoredTargets = new HashSet<>();

    private BlockPos target;
    private PumpkinPathFinder pathFinder;
    private PathProcessor processor;

    private long targetWaitStartTime;
    private int searchTimer;
    private int repathCount;

    private boolean controlsLocked;

    public PumpkinFinderHack()
    {
        super("PumpkinFinder");

        setCategory(Category.BLOCKS);

        addSetting(searchRange);
        addSetting(approachRange);
        addSetting(normalPumpkin);
        addSetting(carvedPumpkin);
        addSetting(jackOLantern);
        addSetting(avoidObstacles);
    }

    @Override
    protected void onEnable()
    {
        ignoredTargets.clear();

        searchTimer = 0;
        repathCount = 0;
        targetWaitStartTime = 0;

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

        ignoredTargets.removeIf(pos -> !isSelectedPumpkin(pos));

        if(target != null && !isSelectedPumpkin(target))
        {
            resetPath();
            searchTimer = 0;
        }

        findAndApproachTarget();
    }

    private void findAndApproachTarget()
    {
        if(target == null)
        {
            if(searchTimer > 0)
            {
                searchTimer--;
                releaseControls();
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
            targetWaitStartTime = 0;
        }

        // Keep movement locked while waiting for the target to be broken.
        if(canReachTarget(target))
        {
            lockControls();

            pathFinder = null;
            processor = null;

            if(targetWaitStartTime == 0)
                targetWaitStartTime = System.currentTimeMillis();

            if(System.currentTimeMillis() - targetWaitStartTime
                >= TARGET_TIMEOUT)
                ignoreTarget();

            return;
        }

        targetWaitStartTime = 0;

        // Create a new pathfinder when needed.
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

        // Calculate the path.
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

        // Convert the calculated path into a processor.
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

        // Recalculate if the path becomes invalid.
        if(!pathFinder.isPathStillValid(processor.getIndex())
            || processor.getTicksOffPath() > 20)
        {
            pathFinder = null;
            processor = null;
            return;
        }

        // Actually move the player along the path.
        lockControls();
        processor.process();

        if(processor.isDone())
        {
            // Keep movement locked after reaching the target.
            lockControls();

            pathFinder = null;
            processor = null;
        }
    }

    private BlockPos findNearestPumpkin()
    {
        BlockPos playerPos =
            BlockPos.containing(MC.player.position());

        Vec3 playerPosition = MC.player.position();

        int range = searchRange.getValueI();
        int verticalRange = Math.min(range, MAX_VERTICAL_RANGE);

        return BlockUtils.getAllInBoxStream(
            playerPos.offset(-range, -verticalRange, -range),
            playerPos.offset(range, verticalRange, range))
            .filter(this::isSelectedPumpkin)
            .filter(pos -> !ignoredTargets.contains(pos))
            .min(Comparator.comparingDouble(
                pos -> pos.distToCenterSqr(playerPosition)))
            .map(BlockPos::immutable)
            .orElse(null);
    }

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

    private boolean canReachTarget(BlockPos pumpkin)
    {
        return getClearFace(
            RotationUtils.getEyesPos(),
            pumpkin,
            approachRange.getValue()) != null;
    }

    private BreakFace getClearFace(
        Vec3 eyes, BlockPos pos, double range)
    {
        Vec3 center = Vec3.atCenterOf(pos);
        double rangeSq = range * range;

        BreakFace best = null;
        double bestDist = Double.MAX_VALUE;

        for(Direction dir : Direction.values())
        {
            Vec3 hit = center.add(
                dir.getStepX() * 0.5,
                dir.getStepY() * 0.5,
                dir.getStepZ() * 0.5);

            Vec3 toEyes = eyes.subtract(hit);

            if(toEyes.x * dir.getStepX()
                + toEyes.y * dir.getStepY()
                + toEyes.z * dir.getStepZ() <= 0)
                continue;

            double dist = eyes.distanceToSqr(hit);

            if(dist > rangeSq || dist >= bestDist)
                continue;

            if(avoidObstacles.isChecked()
                && !hasClearPath(eyes, hit, pos))
                continue;

            best = new BreakFace(hit, dir);
            bestDist = dist;
        }

        return best;
    }

    private boolean hasClearPath(
        Vec3 from, Vec3 to, BlockPos targetPos)
    {
        BlockHitResult result = MC.level.clip(
            new ClipContext(
                from,
                to,
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                MC.player));

        return result.getType() == HitResult.Type.MISS
            || result.getBlockPos().equals(targetPos);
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

        targetWaitStartTime = 0;
        repathCount = 0;
    }

    private record BreakFace(Vec3 hitVec, Direction side)
    {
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
            Vec3 eyes = Vec3.atBottomCenterOf(current)
                .add(0, EYE_HEIGHT, 0);

            double range = approachRange.getValue() - 0.5;

            if(range < 0)
                range = 0;

            if(eyes.distanceToSqr(Vec3.atCenterOf(pumpkin))
                > (range + 1) * (range + 1))
                return done = false;

            return done = getClearFace(
                eyes, pumpkin, range) != null;
        }
    }
}
