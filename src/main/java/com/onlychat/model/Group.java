package com.onlychat.model;

import java.util.List;

/**
 * Group.java
 *
 * A chat group: id, name, who created it, when, and the full
 * list of member user ids. GroupDao.listForUser fills `members`
 * via a second query so the HTTP layer can serve
 * GET /api/groups -> [ { id, name, members:[...] } ] in one trip.
 */
public class Group {
    public final int           id;
    public final String        name;
    public final int           createdBy;
    public final long          createdAt;    // Unix ms
    public final List<Integer> members;      // user ids, includes the creator

    public Group(int id, String name, int createdBy, long createdAt, List<Integer> members) {
        this.id = id;
        this.name = name;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
        this.members = members;
    }

    @Override
    public String toString() {
        return "Group{id=" + id + ", name='" + name + "', members=" + members + "}";
    }
}
