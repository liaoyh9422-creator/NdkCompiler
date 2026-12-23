#include <stdio.h>
#include <stdlib.h>
#include <pthread.h>
#include <unistd.h>

#define NUM_THREADS 4
#define ITERATIONS 5

typedef struct {
    int id;
    int result;
} ThreadData;

void *worker(void *arg) {
    ThreadData *data = (ThreadData *)arg;
    int sum = 0;
    for (int i = 0; i < ITERATIONS; i++) {
        sum += data->id * (i + 1);
        printf("Thread %d: iteration %d, sum=%d\n", data->id, i, sum);
        usleep(100000); /* 100ms */
    }
    data->result = sum;
    return NULL;
}

int main() {
    printf("Multi-threading Demo\n");
    printf("====================\n");
    printf("Creating %d threads...\n\n", NUM_THREADS);

    pthread_t threads[NUM_THREADS];
    ThreadData data[NUM_THREADS];

    for (int i = 0; i < NUM_THREADS; i++) {
        data[i].id = i + 1;
        data[i].result = 0;
        int rc = pthread_create(&threads[i], NULL, worker, &data[i]);
        if (rc) {
            printf("Error: pthread_create failed for thread %d (rc=%d)\n", i, rc);
            return 1;
        }
    }

    for (int i = 0; i < NUM_THREADS; i++) {
        pthread_join(threads[i], NULL);
        printf("Thread %d finished, result=%d\n", data[i].id, data[i].result);
    }

    int total = 0;
    for (int i = 0; i < NUM_THREADS; i++) {
        total += data[i].result;
    }
    printf("\nAll threads done. Total = %d\n", total);
    return 0;
}