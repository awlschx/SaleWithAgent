package com.chx.saleswithagent.Result;

import lombok.Data;

import java.util.List;

@Data
public class SliceResult<T> {
    private List<T> items;
    private boolean hasMore;
    private Long nextCursor;

    public static<T> SliceResult<T> of(List<T> items,boolean hasMore,Long nextCursor){
        SliceResult<T> sr = new SliceResult<>();
        sr.setItems(items);
        sr.setHasMore(hasMore);
        sr.setNextCursor(nextCursor);
        return sr;
    }
}
