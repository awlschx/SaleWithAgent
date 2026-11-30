package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.DTO.Candidate;
import com.chx.saleswithagent.DTO.Slot;

import java.util.List;

public interface ProductsRetriever {
    List<Candidate> productsRetriever(String query , Slot slots, int topK);
}
