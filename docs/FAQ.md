# Frequently asked questions

## Will players notice anything?

No. Blocks, items and the plugin API stay the same. This is also true for Bedrock players who join through Geyser. LinearMC only changes how the server stores the world.

## How much disk space will I save?

It depends on the world. Two public worlds of 2 and 3 GiB became 49% and 57% smaller than with `.mca`. A full overworld region was about 33% smaller and a nearly empty End region about 98% smaller, by estimate. [Performance](performance.md) has the measurements.

## Is it safe?

A clean stop loses nothing. A crash loses the last changes, as on every server, but never leaves a region file half written. Keep backups. [Limitations](limitations.md#what-a-crash-can-lose) says exactly what a crash can lose.

## Can I go back to `.mca`?

Yes, for one world or for all. **Convert the worlds before you change the server jar**, because a stock server cannot read `.linear` files. The [operator manual](../release/OPERATOR-NOTES.md#going-back-to-the-stock-server) has the steps.

## Do I have to convert my worlds?

A world set to `LINEAR`, the default, is converted when the server starts. A world set to `ANVIL` stays as it is. Older Linear files need no conversion.

## Can some worlds stay on `.mca`?

Yes. See [Keeping a world on .mca](../release/OPERATOR-NOTES.md#keeping-a-world-on-mca).

## Which compression level should I use?

Level 6, the default. Do not use 12 or above: in testing, the shutdown ran out of time and chunks were lost.

## Will my server be faster?

Saving and opening regions takes much less CPU than in v1. How much that changes the TPS of a real server was not measured.

## Does it need more memory?

It can. Open regions are kept in the Java heap, so they count against `-Xmx`. [Performance](performance.md#memory) has the sizes.

## Do map tools and world editors work?

Plugins that use the server to read chunks work. A program that opens the region files itself has to support V3 `.linear` files. If it does not, it does not see those chunks.

## Which servers does it work with?

See [Compatibility](../README.md#compatibility).

## Something is wrong. Where do I look?

Run `/linear stats`, then search the log for the lines in [Observability](observability.md#log-lines).
