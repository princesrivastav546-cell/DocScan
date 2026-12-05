#ifndef DOCUMENT_WHITEBOARD_H
#define DOCUMENT_WHITEBOARD_H

#include <opencv2/opencv.hpp>


struct WhitePaperTransformOptions {
    int csBlackPer = 2;
    double csWhitePer = 99.5;
    int gaussKSize = 3;
    double gaussSigma = 1.0;
    double gammaValue = 1.1;
    int cbBlackPer = 2;
    int cbWhitePer = 1;
    int dogKSize = 15;
    int dogSigma1 = 100.0;
    int dogSigma2 = 0.0;
};
void whiteboardEnhance(const cv::Mat &img, cv::Mat &dst, const std::string &optionsJson);

/**
 * Text-focused page enhancement ("Enhance" in CropActivity).
 *
 * CLAHE local contrast on the L channel + edge-preserving detail lift +
 * gentle unsharp mask, tuned for document text legibility. Handles the
 * CV_8UC4 RGBA mat the crop path hands out (bitmap_to_mat) as well as
 * 3-channel and grayscale input; the result is CV_8UC3 RGB (or 1-channel),
 * which mat_to_bitmap writes back to the output bitmap.
 */
void textEnhance(const cv::Mat &img, cv::Mat &res);
#endif //DOCUMENT_WHITEBOARD_H
