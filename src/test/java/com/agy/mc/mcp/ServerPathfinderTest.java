package com.agy.mc.mcp;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ServerPathfinderTest {

    @Test
    void navigatesAroundWallAndAvoidsLava() {
        // Wall blocking x=3 for z=-2..2, lava pit at (3,0,3), open gap at z=4
        Set<BlockPos> wall = Set.of(
                new BlockPos(3, 1, -2), new BlockPos(3, 1, -1), new BlockPos(3, 1, 0),
                new BlockPos(3, 1, 1), new BlockPos(3, 1, 2)
        );
        BlockPos lavaFloor = new BlockPos(3, 0, 3);

        ServerPathfinder.WalkGrid grid = new ServerPathfinder.WalkGrid() {
            @Override
            public boolean isPassable(int x, int y, int z) {
                if (y <= 0) return false;
                if (wall.contains(new BlockPos(x, 1, z)) && (y == 1 || y == 2)) return false;
                return true;
            }

            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                if (y == 0 && new BlockPos(x, y, z).equals(lavaFloor)) return false;
                return y == 0;
            }

            @Override
            public boolean isWater(int x, int y, int z) {
                return false;
            }

            @Override
            public boolean isHazard(int x, int y, int z) {
                return new BlockPos(x, y, z).equals(lavaFloor);
            }
        };

        ServerPathfinder.PathResult res = ServerPathfinder.findPath(
                grid, new BlockPos(0, 1, 0), new BlockPos(6, 1, 0), 1.0);

        assertTrue(res.reachedGoal(), "Pathfinder should route around wall and lava");
        assertFalse(res.waypoints().isEmpty());
        for (BlockPos wp : res.waypoints()) {
            assertFalse(wall.contains(new BlockPos(wp.getX(), 1, wp.getZ())), "Path hit wall: " + wp);
            assertNotEquals(new BlockPos(3, 1, 3), wp, "Path stepped over lava!");
        }
    }

    @Test
    void climbsOneBlockStairsAndDropsSafely() {
        // Elevated platform at x=2..4 (floor y=1, standable y=2), ground elsewhere (floor y=0, standable y=1)
        ServerPathfinder.WalkGrid grid = new ServerPathfinder.WalkGrid() {
            private int floorY(int x) {
                return (x >= 2 && x <= 4) ? 1 : 0;
            }

            @Override
            public boolean isPassable(int x, int y, int z) {
                return y > floorY(x);
            }

            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return y == floorY(x);
            }

            @Override
            public boolean isWater(int x, int y, int z) {
                return false;
            }

            @Override
            public boolean isHazard(int x, int y, int z) {
                return false;
            }
        };

        ServerPathfinder.PathResult res = ServerPathfinder.findPath(
                grid, new BlockPos(0, 1, 0), new BlockPos(6, 1, 0), 0.5);

        assertTrue(res.reachedGoal());
        assertTrue(res.waypoints().stream().anyMatch(p -> p.getY() == 2), "Should step up onto y=2 platform");
        assertTrue(res.endDistance() <= 1.0, "Should reach goal within tolerance, got " + res.endDistance());
        assertEquals(1, res.waypoints().getLast().getY(), "Should safely drop back down to y=1");
    }

    /** Flat floor with a wall along x=3; the wall has a door at z=2 that is crossed along X. */
    private static ServerPathfinder.WalkGrid wallWithDoor(Direction.Axis doorAxis) {
        return new ServerPathfinder.WalkGrid() {
            @Override
            public boolean isPassable(int x, int y, int z) {
                return y >= 1 && (x != 3 || y >= 3);
            }

            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return y == 0; // like a fence, the wall top is too high to stand on
            }

            @Override
            public boolean isWater(int x, int y, int z) {
                return false;
            }

            @Override
            public boolean isHazard(int x, int y, int z) {
                return false;
            }

            @Override
            public Direction.Axis doorAxis(int x, int y, int z) {
                return x == 3 && z == 2 && (y == 1 || y == 2) ? doorAxis : null;
            }
        };
    }

    @Test
    void walksStraightThroughDoorsAndKeepsThemAsWaypoints() {
        ServerPathfinder.PathResult res = ServerPathfinder.findPath(
                wallWithDoor(Direction.Axis.X), new BlockPos(0, 1, 0), new BlockPos(6, 1, 0), 0.5);

        assertTrue(res.reachedGoal());
        int door = res.waypoints().indexOf(new BlockPos(3, 1, 2));
        assertTrue(door >= 0, "The client opens the door at its waypoint: " + res.waypoints());
        assertEquals(2, res.waypoints().get(door + 1).getZ(), "Must leave the doorway straight on");
    }

    @Test
    void doesNotSqueezeThroughADoorSideways() {
        ServerPathfinder.PathResult res = ServerPathfinder.findPath(
                wallWithDoor(Direction.Axis.Z), new BlockPos(0, 1, 0), new BlockPos(6, 1, 0), 0.5);

        assertFalse(res.reachedGoal());
        assertTrue(res.waypoints().stream().allMatch(p -> p.getX() < 3));
    }

    @Test
    void climbsALadderToAHighLedge() {
        // Ground at y=0, a cliff from x=3 on with its top at y=5, and a ladder in front of it at (2, 1..5, 0)
        ServerPathfinder.WalkGrid grid = new ServerPathfinder.WalkGrid() {
            @Override
            public boolean isPassable(int x, int y, int z) {
                return y > (x >= 3 ? 5 : 0);
            }

            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return y == (x >= 3 ? 5 : 0);
            }

            @Override
            public boolean isWater(int x, int y, int z) {
                return false;
            }

            @Override
            public boolean isHazard(int x, int y, int z) {
                return false;
            }

            @Override
            public boolean isClimbable(int x, int y, int z) {
                return x == 2 && z == 0 && y >= 1 && y <= 5;
            }
        };

        ServerPathfinder.PathResult up = ServerPathfinder.findPath(grid, new BlockPos(0, 1, 0), new BlockPos(5, 6, 0), 0.5);
        assertTrue(up.reachedGoal(), "up: " + up.waypoints());
        ServerPathfinder.PathResult down = ServerPathfinder.findPath(grid, new BlockPos(5, 6, 0), new BlockPos(0, 1, 0), 0.5);
        assertTrue(down.reachedGoal(), "down: " + down.waypoints());
    }
}
