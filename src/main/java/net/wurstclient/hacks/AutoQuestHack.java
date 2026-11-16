
/*
 * Copyright (c) 2014-2026 Wurst-Imperium and contributors.
 *
 * This source code is subject to the terms of the GNU General
 * Public License, version 3.
 */

package net.wurstclient.hacks;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.ClickType;

import net.wurstclient.Category;
import net.wurstclient.events.UpdateListener;
import net.wurstclient.hack.Hack;
import net.wurstclient.settings.CheckboxSetting;

public final class AutoQuestHack extends Hack implements UpdateListener
{
	private static final int QUEST1_INTERVAL = 7 * 20;
	private static final int QUEST2_INTERVAL = 6 * 20;
	
	private static final int QUEST1_DELAY = 30;
	private static final int QUEST2_DELAY = 20;
	private static final int QUEST2_GUI_DELAY = 20;
	private static final int GUI_TIMEOUT = 5 * 20;
	
	private final CheckboxSetting quest1 = new CheckboxSetting("Quest 1", true);
	private final CheckboxSetting quest2 = new CheckboxSetting("Quest 2", false);
	
	private int quest1Timer;
	private int quest2Timer;
	private boolean quest1Pending;
	private boolean quest2Pending;
	
	private int activeRoutine;
	private int step;
	private int waitTimer;
	
	private boolean waitingForGui;
	private boolean requireNewContainer;
	private int previousContainerId;
	private int guiTimeout;
	
	public AutoQuestHack()
	{
		super("AutoQuest");
		setCategory(Category.ITEMS);
		addSetting(quest1);
		addSetting(quest2);
	}
	
	@Override
	protected void onEnable()
	{
		resetState();
		EVENTS.add(UpdateListener.class, this);
	}
	
	@Override
	protected void onDisable()
	{
		EVENTS.remove(UpdateListener.class, this);
		resetState();
	}
	
	private void resetState()
	{
		quest1Timer = quest2Timer = 0;
		quest1Pending = quest2Pending = false;
		finishRoutine();
	}
	
	@Override
	public void onUpdate()
	{
		if(MC.player == null || MC.getConnection() == null
			|| MC.gameMode == null)
			return;
		
		if(activeRoutine == 1 && !quest1.isChecked()
			|| activeRoutine == 2 && !quest2.isChecked())
			finishRoutine();
		
		updateRoutineTimers();
		
		if(waitingForGui)
		{
			handleQuestGui();
			return;
		}
		
		if(activeRoutine != 0)
		{
			handleRoutineDelay();
			return;
		}
		
		if(quest1Pending)
			startRoutine(1);
		else if(quest2Pending)
			startRoutine(2);
	}
	
	private void updateRoutineTimers()
	{
		if(!quest1.isChecked())
		{
			quest1Timer = 0;
			quest1Pending = false;
		}else if(activeRoutine != 1 && !quest1Pending
			&& ++quest1Timer >= QUEST1_INTERVAL)
			quest1Pending = true;
		
		if(!quest2.isChecked())
		{
			quest2Timer = 0;
			quest2Pending = false;
		}else if(activeRoutine != 2 && !quest2Pending
			&& ++quest2Timer >= QUEST2_INTERVAL)
			quest2Pending = true;
	}
	
	private void startRoutine(int routine)
	{
		activeRoutine = routine;
		step = 0;
		openQuestGui();
	}
	
	private void openQuestGui()
	{
		previousContainerId = MC.screen instanceof AbstractContainerScreen<?> s
			? s.getMenu().containerId : -1;
		MC.player.connection.sendCommand("quest");
		waitForGui(true);
	}
	
	// requireNew = false: accept the current container too
	// (server may just update items in the same GUI)
	private void waitForGui(boolean requireNew)
	{
		waitingForGui = true;
		requireNewContainer = requireNew;
		guiTimeout = GUI_TIMEOUT;
	}
	
	private void handleRoutineDelay()
	{
		if(waitTimer <= 0 || --waitTimer > 0)
			return;
		
		if(activeRoutine == 1 && step == 1)
		{
			step = 2;
			openQuestGui();
		}else if(activeRoutine == 2 && step == 1)
		{
			step = 2;
			waitForGui(false);
		}else if(activeRoutine == 2 && step == 3)
		{
			step = 4;
			openQuestGui();
		}else if(activeRoutine == 2 && step == 5)
		{
			step = 6;
			waitForGui(false);
		}
	}
	
	private void handleQuestGui()
	{
		if(--guiTimeout <= 0)
		{
			finishRoutine();
			return;
		}
		
		if(!(MC.screen instanceof AbstractContainerScreen<?> screen))
			return;
		
		if(requireNewContainer
			&& screen.getMenu().containerId == previousContainerId)
			return;
		
		waitingForGui = false;
		
		if(activeRoutine == 1)
			handleQuest1(screen);
		else if(activeRoutine == 2)
			handleQuest2(screen);
	}
	
	private void handleQuest1(AbstractContainerScreen<?> screen)
	{
		if(step == 0)
		{
			if(!clickQuestSlot(screen, 27))
			{
				finishRoutine();
				return;
			}
			step = 1;
			waitTimer = QUEST1_DELAY;
		}else if(step == 2)
		{
			clickQuestSlot(screen, 28);
			finishRoutine();
		}
	}
	
	private void handleQuest2(AbstractContainerScreen<?> screen)
	{
		switch(step)
		{
			case 0 -> clickThen(screen, 52, 1, QUEST2_DELAY);     // slot 53
			case 2 -> clickThen(screen, 3, 3, QUEST2_GUI_DELAY);  // slot 4
			case 4 -> clickThen(screen, 52, 5, QUEST2_DELAY);     // slot 53
			case 6 ->                                             // slot 5
			{
				clickQuestSlot(screen, 4);
				finishRoutine();
			}
			default -> finishRoutine();
		}
	}
	
	private void clickThen(AbstractContainerScreen<?> screen, int slot,
		int nextStep, int delay)
	{
		if(!clickQuestSlot(screen, slot))
		{
			finishRoutine();
			return;
		}
		step = nextStep;
		waitTimer = delay;
	}
	
	private boolean clickQuestSlot(AbstractContainerScreen<?> screen,
		int slotIndex)
	{
		if(screen.getMenu().slots.size() <= slotIndex)
			return false;
		
		MC.gameMode.handleInventoryMouseClick(screen.getMenu().containerId,
			slotIndex, 0, ClickType.PICKUP, MC.player);
		return true;
	}
	
	private void finishRoutine()
	{
		if(activeRoutine == 1)
		{
			quest1Timer = 0;
			quest1Pending = false;
		}else if(activeRoutine == 2)
		{
			quest2Timer = 0;
			quest2Pending = false;
		}
		
		activeRoutine = 0;
		step = 0;
		waitTimer = 0;
		waitingForGui = false;
		requireNewContainer = false;
		previousContainerId = -1;
		guiTimeout = 0;
	}
}
