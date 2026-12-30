package dev.mego.s2w.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.CommonColors;

/** Matches DirectJoinServerScreen. The value is a Steam lobby ID and never an address for DNS. */
public final class LobbyCodeScreen extends Screen {
    private static final Component LABEL = Component.translatable("s2w.code");
    private final SteamScreen parent;
    private EditBox input;
    private Button join;
    private String value = "";

    LobbyCodeScreen(SteamScreen parent) {
        super(Component.translatable("s2w.join_code"));
        this.parent = parent;
    }

    @Override protected void init() {
        int left = width / 2 - 100;
        int top = height / 4 + 108;
        input = addRenderableWidget(new EditBox(font, left, 116, 200, 20, LABEL));
        input.setMaxLength(24);
        input.setValue(value);
        join = addRenderableWidget(Button.builder(Component.translatable("s2w.join"), b -> connect())
                .bounds(left, top, 200, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
                .bounds(left, top + 24, 200, 20).build());
        input.setResponder(text -> {
            value = text;
            join.active = parse(value) != 0;
        });
        join.active = parse(value) != 0;
    }

    static long parse(String text) {
        try {
            long id = Long.parseUnsignedLong(text.strip());
            // Public universe, chat account, lobby bit and a nonzero account ID.
            return (id >>> 56) == 1 && ((id >>> 52) & 15) == 8 && (id & (1L << 50)) != 0 && (int) id != 0 ? id : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private void connect() {
        long lobby = parse(value);
        if (lobby != 0) parent.join(lobby, 0);
    }

    @Override protected void setInitialFocus() { setInitialFocus(input); }

    @Override public boolean keyPressed(KeyEvent key) {
        if (input.isFocused() && key.isConfirmation()) {
            if (join.active) connect();
            return true;
        }
        return super.keyPressed(key);
    }

    @Override public void onClose() { minecraft.gui.setScreen(parent); }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics) {
        super.extractRenderState(graphics);
        graphics.centeredText(font, title, width / 2, 20, CommonColors.WHITE);
        graphics.text(font, LABEL, width / 2 - 100, 100, CommonColors.TEXT_GRAY);
    }
}
