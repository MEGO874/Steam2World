package dev.mego.s2w.client;

import dev.mego.s2w.session.SessionView;
import dev.mego.s2w.steam.Steam;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.CommonColors;

import java.util.HashSet;
import java.util.Set;

/** Uses the same selection, scrolling, separators and narration as Minecraft's server lists. */
final class PlayerListWidget extends ObjectSelectionList<PlayerListWidget.Entry> {
    record Player(long id, String name, long lobby, boolean guest) {}

    private final Runnable selected;
    private final Runnable activate;

    PlayerListWidget(Minecraft client, int width, HeaderAndFooterLayout layout, Runnable selected, Runnable activate) {
        super(client, width, layout.getContentHeight(), layout.getHeaderHeight(), 32);
        this.selected = selected;
        this.activate = activate;
    }

    void populate(SessionView view, boolean hosting, long previous) {
        Set<Long> seen = new HashSet<>();
        if (hosting) {
            for (var guest : view.guests()) {
                seen.add(guest.id());
                addEntry(new Entry(new Player(guest.id(), guest.name(), 0, true), "in_world"));
            }
        }
        for (Steam.Friend friend : view.friends()) {
            if (seen.contains(friend.id()) || (!hosting && friend.lobby() == 0)) continue;
            addEntry(new Entry(new Player(friend.id(), friend.name(), friend.lobby(), false),
                    hosting ? "online" : "friend_world"));
        }
        for (Entry entry : children()) if (entry.player.id() == previous) setSelected(entry);
    }

    @Override public int getRowWidth() { return Math.min(304, getWidth() - 32); }

    Player current() { return getSelected() == null ? null : getSelected().player; }

    @Override public void setSelected(Entry entry) {
        super.setSelected(entry);
        if (selected != null) selected.run();
    }

    @Override public boolean keyPressed(KeyEvent key) {
        if (key.isConfirmation() && current() != null) {
            activate.run();
            return true;
        }
        return super.keyPressed(key);
    }

    final class Entry extends ObjectSelectionList.Entry<Entry> {
        private final Player player;
        private final Component detail;

        private Entry(Player player, String description) {
            this.player = player;
            this.detail = Component.translatable("s2w." + description);
        }

        @Override public Component getNarration() {
            return Component.literal(player.name()).append(", ").append(detail);
        }

        @Override public void extractContent(GuiGraphicsExtractor graphics, boolean hovered) {
            var font = minecraft.font;
            int x = getContentX() + 2;
            int y = getContentYMiddle();
            String name = font.plainSubstrByWidth(player.name(), getContentWidth() - 4);
            graphics.text(font, name, x, y - 10, CommonColors.WHITE);
            graphics.text(font, detail, x, y + 2, CommonColors.GRAY);
        }

        @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            if (!event.isLeftMouse()) return false;
            setSelected(this);
            if (doubleClick) activate.run();
            return true;
        }
    }
}
