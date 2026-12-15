	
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
