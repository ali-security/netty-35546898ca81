/*
 * Copyright 2025 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version 2.0 (the
 * "License"); you may not use this file except in compliance with the License. You may obtain a
 * copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.netty.handler.codec.http2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.compression.Brotli;
import io.netty.handler.codec.compression.BrotliEncoder;
import io.netty.handler.codec.compression.SnappyFrameEncoder;
import io.netty.handler.codec.compression.ZlibCodecFactory;
import io.netty.handler.codec.compression.ZlibWrapper;
import io.netty.handler.codec.compression.Zstd;
import io.netty.handler.codec.compression.ZstdEncoder;
import io.netty.handler.codec.http.HttpHeaderNames;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

public class DelegatingDecompressorFrameListenerTest {

    static String[] encodings() {
        List<String> encodings = new ArrayList<String>();
        encodings.add("gzip");
        encodings.add("deflate");
        if (Brotli.isAvailable()) {
            encodings.add("br");
        }
        if (Zstd.isAvailable()) {
            encodings.add("zstd");
        }
        encodings.add("snappy");
        return encodings.toArray(new String[0]);
    }

    private static ChannelHandler newEncoder(String encoding) {
        if ("gzip".equals(encoding)) {
            return ZlibCodecFactory.newZlibEncoder(ZlibWrapper.GZIP);
        }
        if ("deflate".equals(encoding)) {
            return ZlibCodecFactory.newZlibEncoder(ZlibWrapper.ZLIB);
        }
        if ("br".equals(encoding)) {
            return new BrotliEncoder();
        }
        if ("zstd".equals(encoding)) {
            return new ZstdEncoder();
        }
        return new SnappyFrameEncoder();
    }

    @ParameterizedTest
    @MethodSource("encodings")
    public void testZipBomb(String encoding) throws Exception {
        int chunkSize = 1024 * 1024;
        int numberOfChunks = 256;
        int memoryLimit = chunkSize * 128;

        EmbeddedChannel compressionChannel = new EmbeddedChannel(newEncoder(encoding));
        // Keep the compressing side off the shared default allocator; only the decompressing side is measured.
        compressionChannel.config().setAllocator(UnpooledByteBufAllocator.DEFAULT);
        ByteBuf compressed = Unpooled.buffer();
        for (int i = 0; i <= numberOfChunks; i++) {
            if (i < numberOfChunks) {
                ByteBuf in = compressionChannel.alloc().buffer(chunkSize);
                in.writeZero(chunkSize);
                compressionChannel.writeOutbound(in);
            } else {
                compressionChannel.close();
            }
            for (;;) {
                ByteBuf buf = compressionChannel.readOutbound();
                if (buf == null) {
                    break;
                }
                compressed.writeBytes(buf);
                buf.release();
            }
        }

        PooledByteBufAllocator allocator = new PooledByteBufAllocator(false);
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        channel.config().setAllocator(allocator);
        ChannelHandlerContext ctx = channel.pipeline().firstContext();

        Http2Connection connection = new DefaultHttp2Connection(true);
        connection.local().flowController(mock(Http2LocalFlowController.class));
        ZipBombFrameListener frameListener = new ZipBombFrameListener(allocator, memoryLimit);
        DelegatingDecompressorFrameListener listener =
                new DelegatingDecompressorFrameListener(connection, frameListener);

        connection.remote().createStream(3, false);
        Http2Headers headers = new DefaultHttp2Headers().method("POST").path("/")
                .set(HttpHeaderNames.CONTENT_ENCODING, encoding);
        listener.onHeadersRead(ctx, 3, headers, 0, false);
        try {
            listener.onDataRead(ctx, 3, compressed, 0, true);
        } finally {
            compressed.release();
            channel.finishAndReleaseAll();
        }

        assertEquals((long) chunkSize * numberOfChunks, frameListener.total);
        assertTrue(frameListener.endOfStream);
    }

    private static final class ZipBombFrameListener extends Http2FrameAdapter {
        private final PooledByteBufAllocator allocator;
        private final int memoryLimit;
        long total;
        boolean endOfStream;

        ZipBombFrameListener(PooledByteBufAllocator allocator, int memoryLimit) {
            this.allocator = allocator;
            this.memoryLimit = memoryLimit;
        }

        @Override
        public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding,
                              boolean endOfStream) {
            assertTrue(allocator.metric().usedHeapMemory() < memoryLimit);
            assertTrue(allocator.metric().usedDirectMemory() < memoryLimit);

            int processed = data.readableBytes() + padding;
            total += data.readableBytes();
            if (endOfStream) {
                this.endOfStream = true;
            }
            return processed;
        }
    }
}
