package net.cmdalias;

import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;

// Mixin selection happens before Fabric calls the mod initializer.
public final class ProxyMixinPlugin implements IMixinConfigPlugin {
	@Override
	public boolean shouldApplyMixin(String target, String mixin) {
		if (!mixin.endsWith(".ClientboundCustomPayloadPacketMixin")) return true;
		var config = FabricLoader.getInstance().getConfigDir().resolve("cmdalias.json");
		try (var reader = Files.newBufferedReader(config)) {
			var enabled = JsonParser.parseReader(reader).getAsJsonObject().get("proxy_enabled");
			return enabled != null && enabled.isJsonPrimitive() && enabled.getAsBoolean();
		} catch (IOException | RuntimeException invalidConfig) {
			return false;
		}
	}

	@Override public void onLoad(String mixinPackage) {}
	@Override public String getRefMapperConfig() { return null; }
	@Override public void acceptTargets(Set<String> mine, Set<String> others) {}
	@Override public List<String> getMixins() { return null; }
	@Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
	@Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
