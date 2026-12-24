package com.claw.core.model;

import java.util.*;

/** Session plan, independent of history compaction. Indexes shown to humans start at one. */
public final class TaskBoard {
    public enum Status { pending, active, done }
    public record Item(String text, Status status) {
        public Item {
            if (text == null || text.isBlank() || text.length() > 300 || text.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("Expected single-line task text of 1 to 300 characters");
            Objects.requireNonNull(status,"Missing task status");
        }
    }
    private List<Item> items = List.of();
    public synchronized List<Item> items() { return items; }

    public synchronized void replace(List<Item> next) {
        if (next.size() > 30) throw new IllegalArgumentException("At most 30 tasks");
        if (next.stream().filter(t -> t.status() == Status.active).count() > 1)
            throw new IllegalArgumentException("Only one task may be active");
        items = List.copyOf(next);
    }

    public synchronized void add(String text) {
        var next = new ArrayList<>(items);
        next.add(new Item(text,Status.pending));
        replace(next);
    }

    public synchronized void change(int index, Status status) {
        if (index < 1 || index > items.size()) throw new IllegalArgumentException("Unknown task number");
        var next = new ArrayList<>(items);
        if (status == Status.active) next.replaceAll(item -> item.status() == Status.active
                ? new Item(item.text(),Status.pending) : item);
        if (status == null) next.remove(index-1);
        else next.set(index-1,new Item(next.get(index-1).text(),status));
        replace(next);
    }

    public synchronized String render() {
        if (items.isEmpty()) return "No tasks.";
        StringJoiner out = new StringJoiner("\n");
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            String mark = switch (item.status()) {
                case pending -> " ";
                case active -> ">";
                case done -> "x";
            };
            out.add((i+1) + ". [" + mark + "] " + item.text());
        }
        return out.toString();
    }
}
