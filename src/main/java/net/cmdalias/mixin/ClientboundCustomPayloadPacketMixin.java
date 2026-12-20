package net.cmdalias.mixin;

import net.cmdalias.ProxyConnect;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.charset.StandardCharsets;

@Mixin(ClientboundCustomPayloadPacket.class)
abstract class ClientboundCustomPayloadPacketMixin {
	@Shadow @Final @Mutable
	private static StreamCodec<RegistryFriendlyByteBuf, ClientboundCustomPayloadPacket> GAMEPLAY_STREAM_CODEC;

	@Inject(method = "<clinit>", at = @At("RETURN"))
	private static void cmdalias$encodeProxyConnect(CallbackInfo callback) {
		var delegate = GAMEPLAY_STREAM_CODEC;
		GAMEPLAY_STREAM_CODEC = StreamCodec.of((buffer, packet) -> {
			if (packet.payload() instanceof ProxyConnect.Connect connect) {
				// Encode only our outbound packet; leave ownership of the shared channel alone.
				buffer.writeIdentifier(connect.type().id());
				buffer.writeShort(7);
				buffer.writeBytes("Connect".getBytes(StandardCharsets.US_ASCII));
				buffer.writeShort(connect.server().length());
				buffer.writeBytes(connect.server().getBytes(StandardCharsets.US_ASCII));
			} else {
				delegate.encode(buffer, packet);
			}
		}, delegate::decode);
	}
}
