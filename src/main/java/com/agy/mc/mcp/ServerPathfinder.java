package com.agy.mc.mcp;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Lightweight 3D A* pathfinder running on Minecraft's ServerLevel block grid.
 * Handles flat movement, diagonal corner-clearance checks, 1-block jump step-ups,
 * safe 1-3 block drop-downs, ladders, doors and fence gates, water swimming, and hazard avoidance (lava/fire/cactus).
 */
public final class ServerPathfinder {
    private static final int MAX_EXPANSIONS = 6000;
    private static final int MAX_HORIZONTAL_RANGE = 64;

    private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    public interface WalkGrid {
        boolean isPassable(int x, int y, int z);
        boolean isSolidFloor(int x, int y, int z);
        boolean isWater(int x, int y, int z);
        boolean isHazard(int x, int y, int z);

        /** Axis along which a door or closed fence gate here can be walked through, or null if there is none. */
        default Direction.Axis doorAxis(int x, int y, int z) {
            return null;
        }

        /** A ladder or vine that holds the player. */
        default boolean isClimbable(int x, int y, int z) {
            return false;
        }
    }

    public record PathResult(List<BlockPos> waypoints, boolean reachedGoal, double endDistance) {}

    private static final class Node implements Comparable<Node> {
        final BlockPos pos;
        final double g;
        final double f;
        final Node parent;

        Node(BlockPos pos, double g, double f, Node parent) {
            this.pos = pos;
            this.g = g;
            this.f = f;
            this.parent = parent;
        }

        @Override
        public int compareTo(Node o) {
            return Double.compare(this.f, o.f);
        }
    }

    private ServerPathfinder() {}

    public static PathResult findPath(ServerLevel level, BlockPos start, BlockPos goal, double goalTolerance) {
        return findPath(grid(level), start, goal, goalTolerance);
    }

    /** The height closest to pos in its column where a player can stand, or its own height if there is none. */
    public static int nearestStandableY(ServerLevel level, BlockPos pos, int range) {
        WalkGrid grid = grid(level);
        for (int offset = 0; offset <= range; offset++) {
            for (int y : new int[]{pos.getY() + offset, pos.getY() - offset}) {
                if (isStandable(grid, pos.getX(), y, pos.getZ())) return y;
            }
        }
        return pos.getY();
    }

    public static boolean isStandable(ServerLevel level, BlockPos pos) {
        return isStandable(grid(level), pos.getX(), pos.getY(), pos.getZ());
    }

    private static WalkGrid grid(ServerLevel level) {
        return new WalkGrid() {
            @Override
            public boolean isPassable(int x, int y, int z) {
                BlockPos p = new BlockPos(x, y, z);
                BlockState s = stateAt(level, p);
                if (isBlockHazard(s)) return false;
                if (isLadder(s) || s.isAir() || s.getFluidState().is(Fluids.WATER) || s.getFluidState().is(Fluids.FLOWING_WATER)) {
                    return true;
                }
                return s.getCollisionShape(level, p).isEmpty();
            }

            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                BlockPos p = new BlockPos(x, y, z);
                BlockState s = stateAt(level, p);
                if (isBlockHazard(s)) return false;
                // Measured at the centre: fences and walls are 1.5 high, too high to jump on, and an open trapdoor has no floor there.
                double top = s.getCollisionShape(level, p).max(Direction.Axis.Y, 0.5, 0.5);
                return top > 0.0 && top <= 1.0;
            }

            @Override
            public boolean isWater(int x, int y, int z) {
                BlockState s = stateAt(level, new BlockPos(x, y, z));
                return s.getFluidState().is(Fluids.WATER) || s.getFluidState().is(Fluids.FLOWING_WATER);
            }

            @Override
            public boolean isHazard(int x, int y, int z) {
                return isBlockHazard(stateAt(level, new BlockPos(x, y, z)));
            }

            @Override
            public boolean isClimbable(int x, int y, int z) {
                return isLadder(stateAt(level, new BlockPos(x, y, z)));
            }

            @Override
            public Direction.Axis doorAxis(int x, int y, int z) {
                BlockState s = stateAt(level, new BlockPos(x, y, z));
                if (s.getBlock() instanceof DoorBlock door && (s.getValue(DoorBlock.OPEN) || door.type().canOpenByHand())) {
                    return s.getValue(DoorBlock.FACING).getAxis();
                }
                if (s.getBlock() instanceof FenceGateBlock && !s.getValue(FenceGateBlock.OPEN)) {
                    return s.getValue(FenceGateBlock.FACING).getAxis();
                }
                return null;
            }
        };
    }

    /** Scaffolding is climbed in its own way, which the walker does not know. */
    private static boolean isLadder(BlockState s) {
        return s.is(BlockTags.CLIMBABLE) && !s.is(Blocks.SCAFFOLDING);
    }

    /** Chunks that are not loaded count as walls, so a search never loads or generates terrain. */
    private static BlockState stateAt(ServerLevel level, BlockPos pos) {
        return level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4) ? level.getBlockState(pos) : Blocks.BARRIER.defaultBlockState();
    }

    private static boolean isBlockHazard(BlockState s) {
        return s.is(Blocks.LAVA)
                || s.is(Blocks.FIRE)
                || s.is(Blocks.SOUL_FIRE)
                || s.is(Blocks.MAGMA_BLOCK)
                || s.is(Blocks.CACTUS)
                || s.is(Blocks.CAMPFIRE)
                || s.is(Blocks.SOUL_CAMPFIRE)
                || s.is(Blocks.SWEET_BERRY_BUSH)
                || s.is(Blocks.WITHER_ROSE)
                || s.getFluidState().is(Fluids.LAVA)
                || s.getFluidState().is(Fluids.FLOWING_LAVA);
    }

    public static PathResult findPath(WalkGrid grid, BlockPos start, BlockPos goal, double goalTolerance) {
        double tolSq = Math.max(0.8, goalTolerance) * Math.max(0.8, goalTolerance);

        // Snap start down to solid ground if slightly airborne (up to 2 blocks)
        BlockPos effectiveStart = start;
        for (int dy = 0; dy <= 2; dy++) {
            BlockPos cand = start.below(dy);
            if (isStandable(grid, cand.getX(), cand.getY(), cand.getZ())) {
                effectiveStart = cand;
                break;
            }
        }

        PriorityQueue<Node> open = new PriorityQueue<>();
        Map<BlockPos, Double> bestG = new HashMap<>();
        Set<BlockPos> closed = new HashSet<>();

        double startH = heuristic(effectiveStart, goal);
        Node root = new Node(effectiveStart, 0.0, startH, null);
        open.add(root);
        bestG.put(effectiveStart, 0.0);

        Node bestNode = root;
        double bestDistSq = effectiveStart.distSqr(goal);
        boolean reached = bestDistSq <= tolSq;

        int expansions = 0;
        while (!open.isEmpty() && expansions < MAX_EXPANSIONS) {
            Node cur = open.poll();
            if (!closed.add(cur.pos)) {
                continue;
            }

            double dSq = cur.pos.distSqr(goal);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestNode = cur;
            }
            if (dSq <= tolSq) {
                reached = true;
                bestNode = cur;
                break;
            }

            expansions++;
            int cx = cur.pos.getX();
            int cy = cur.pos.getY();
            int cz = cur.pos.getZ();

            if (Math.abs(cx - effectiveStart.getX()) > MAX_HORIZONTAL_RANGE
                    || Math.abs(cz - effectiveStart.getZ()) > MAX_HORIZONTAL_RANGE) {
                continue;
            }

            // 1. Cardinal moves: flat, 1-block jump up, or 1-3 block safe drop down
            Direction.Axis door = grid.doorAxis(cx, cy, cz);
            for (int[] d : CARDINALS) {
                int nx = cx + d[0];
                int nz = cz + d[1];
                Direction.Axis axis = d[0] != 0 ? Direction.Axis.X : Direction.Axis.Z;
                if (door != null && door != axis) {
                    continue;
                }

                // Flat step
                if (canEnter(grid, nx, cy, nz, axis)) {
                    double stepCost = grid.isWater(nx, cy, nz) ? 1.8 : 1.0;
                    relax(open, bestG, closed, cur, new BlockPos(nx, cy, nz), cur.g + stepCost, goal);
                } else {
                    // 1-block step up (requires headroom at cur + 2)
                    if (grid.isPassable(cx, cy + 2, cz) && canEnter(grid, nx, cy + 1, nz, axis)) {
                        relax(open, bestG, closed, cur, new BlockPos(nx, cy + 1, nz), cur.g + 1.45, goal);
                    }
                    // Safe drop-down 1..3 blocks (must clear current height at target)
                    if (grid.isPassable(nx, cy, nz) && grid.isPassable(nx, cy + 1, nz)) {
                        for (int drop = 1; drop <= 3; drop++) {
                            int ny = cy - drop;
                            if (!grid.isPassable(nx, ny, nz)) {
                                break;
                            }
                            if (isStandable(grid, nx, ny, nz)) {
                                relax(open, bestG, closed, cur, new BlockPos(nx, ny, nz), cur.g + 1.1 + 0.25 * drop, goal);
                                break;
                            }
                        }
                    }
                }
            }

            // 2. Straight up or down a ladder
            if (grid.isClimbable(cx, cy, cz) && grid.isClimbable(cx, cy + 1, cz) && grid.isPassable(cx, cy + 2, cz)) {
                relax(open, bestG, closed, cur, new BlockPos(cx, cy + 1, cz), cur.g + 1.6, goal);
            }
            if (grid.isClimbable(cx, cy - 1, cz)) {
                relax(open, bestG, closed, cur, new BlockPos(cx, cy - 1, cz), cur.g + 1.3, goal);
            }

            // 3. Diagonal flat moves (strict corner clearance so player never snags on walls/trees)
            for (int[] d : door == null ? DIAGONALS : new int[0][]) {
                int nx = cx + d[0];
                int nz = cz + d[1];
                if (isStandable(grid, nx, cy, nz)
                        && grid.isPassable(cx + d[0], cy, cz) && grid.isPassable(cx + d[0], cy + 1, cz)
                        && grid.isPassable(cx, cy, cz + d[1]) && grid.isPassable(cx, cy + 1, cz + d[1])) {
                    double stepCost = grid.isWater(nx, cy, nz) ? 2.4 : 1.414;
                    relax(open, bestG, closed, cur, new BlockPos(nx, cy, nz), cur.g + stepCost, goal);
                }
            }
        }

        List<BlockPos> raw = new ArrayList<>();
        for (Node n = bestNode; n != null; n = n.parent) {
            raw.add(n.pos);
        }
        Collections.reverse(raw);
        // Drop starting block itself if we have subsequent steps
        if (raw.size() > 1) {
            raw = raw.subList(1, raw.size());
        }
        List<BlockPos> compact = compactWaypoints(grid, raw);
        return new PathResult(compact, reached, Math.sqrt(bestDistSq));
    }

    private static void relax(PriorityQueue<Node> open, Map<BlockPos, Double> bestG, Set<BlockPos> closed,
                              Node parent, BlockPos next, double nextG, BlockPos goal) {
        if (closed.contains(next)) return;
        Double existing = bestG.get(next);
        if (existing == null || nextG < existing) {
            bestG.put(next, nextG);
            open.add(new Node(next, nextG, nextG + heuristic(next, goal), parent));
        }
    }

    private static boolean isStandable(WalkGrid grid, int x, int y, int z) {
        if (!grid.isPassable(x, y, z) || !grid.isPassable(x, y + 1, z)) {
            return false;
        }
        if (grid.isHazard(x, y - 1, z)) {
            return false;
        }
        return grid.isSolidFloor(x, y - 1, z) || grid.isWater(x, y, z) || grid.isClimbable(x, y, z);
    }

    /** Standable, or a doorway crossed straight on. */
    private static boolean canEnter(WalkGrid grid, int x, int y, int z, Direction.Axis axis) {
        if (isStandable(grid, x, y, z)) {
            return true;
        }
        return grid.doorAxis(x, y, z) == axis
                && (grid.isPassable(x, y + 1, z) || grid.doorAxis(x, y + 1, z) == axis)
                && grid.isSolidFloor(x, y - 1, z);
    }

    private static double heuristic(BlockPos a, BlockPos b) {
        double dx = Math.abs(a.getX() - b.getX());
        double dy = Math.abs(a.getY() - b.getY());
        double dz = Math.abs(a.getZ() - b.getZ());
        // Octile distance + vertical bias
        double diag = Math.min(dx, dz);
        double straight = Math.max(dx, dz) - diag;
        return diag * 1.414 + straight + dy * 1.3;
    }

    /**
     * Merges consecutive collinear flat segments while preserving every turn, jump, drop, and door waypoint.
     */
    private static List<BlockPos> compactWaypoints(WalkGrid grid, List<BlockPos> raw) {
        if (raw.size() <= 2) {
            return new ArrayList<>(raw);
        }
        List<BlockPos> out = new ArrayList<>();
        out.add(raw.getFirst());
        for (int i = 1; i < raw.size() - 1; i++) {
            BlockPos prev = raw.get(i - 1);
            BlockPos cur = raw.get(i);
            BlockPos next = raw.get(i + 1);
            int dx1 = cur.getX() - prev.getX();
            int dy1 = cur.getY() - prev.getY();
            int dz1 = cur.getZ() - prev.getZ();
            int dx2 = next.getX() - cur.getX();
            int dy2 = next.getY() - cur.getY();
            int dz2 = next.getZ() - cur.getZ();
            // Keep any elevation change or direction change, plus periodic checkpoints every 6 blocks
            boolean sameFlatDir = (dy1 == 0 && dy2 == 0 && dx1 == dx2 && dz1 == dz2);
            boolean door = grid.doorAxis(cur.getX(), cur.getY(), cur.getZ()) != null; // the client opens the door at its waypoint
            if (!sameFlatDir || door || out.getLast().distSqr(cur) >= 36.0) {
                out.add(cur);
            }
        }
        out.add(raw.getLast());
        return out;
    }
}
